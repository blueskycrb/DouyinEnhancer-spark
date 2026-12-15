package io.github.twyora.douyinenhancer.hook.spark

import android.content.Context
import com.highcapable.yukihookapi.hook.log.YLog
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 续火花用的 IM 反射桥。只依赖 Java 反射 + 宿主 classloader，不引入额外依赖。
 * 会话读取和文本发送都走 IM SDK 的稳定接口（非混淆业务类），跨版本通用。
 */
internal object SparkImBridge {
    private const val TAG = "DailySpark"

    private const val SDK_MANAGER = "com.bytedance.ies.im.core.sdk.SDKManager"
    private const val CONV_MODEL_SERVICE = "getIIMSdkModelService"
    private const val CONV_LIST_MODEL = "getConversationListModel"
    private const val GSON_UTIL = "com.bytedance.ies.im.core.api.utils.GsonUtil"
    private const val CONV_LIST_API = "com.bytedance.ies.im.core.api.client.ConversationListModel"
    private const val MULTI_INSTANCE_HELPER = "com.bytedance.ies.im.core.sdk.MultiInstanceHelperKt"
    private const val MESSAGE_UTILS = "com.bytedance.im.core.internal.utils.IMessageUtils"
    private const val TEXT_CONTENT = "com.ss.android.ugc.aweme.im.sdk.chat.model.TextContent"
    private const val REQUEST_LISTENER = "com.bytedance.im.core.client.callback.IRequestListener"
    private const val ACCOUNT_PROXY = "com.ss.android.ugc.aweme.account.AccountProxyService"
    private const val MSG_TYPE_TEXT = 7

    @Volatile
    private var loader: ClassLoader? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        loader = context.classLoader
        SparkUserProfiles.init(context.classLoader)
    }

    fun hostContext(): Context = appContext ?: error("宿主 Context 不可用")

    private fun cl(): ClassLoader = loader ?: error("SparkImBridge 未初始化")

    private fun fieldsOf(type: Class<*>): Map<String, Field> {
        val out = LinkedHashMap<String, Field>()
        var node: Class<*>? = type
        while (node != null && node != Any::class.java) {
            node.declaredFields.forEach { f ->
                if (!Modifier.isStatic(f.modifiers)) {
                    f.isAccessible = true
                    out.putIfAbsent(f.name, f)
                }
            }
            node = node.superclass
        }
        return out
    }

    private fun Any.get(name: String): Any? =
        fieldsOf(javaClass)[name]?.let { runCatching { it.get(this) }.getOrNull() }

    private fun Any.getter(name: String): Any? =
        runCatching { javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(this) }.getOrNull()

    private fun currentUserId(): String? = runCatching {
        val proxy = Class.forName(ACCOUNT_PROXY, false, cl())
        val service = proxy.getDeclaredMethod("userService").invoke(null)
        service?.javaClass?.getMethod("getCurUserId")?.invoke(service) as? String
    }.getOrNull()

    private fun sdkClient(): Any? = runCatching {
        val sdk = Class.forName(SDK_MANAGER, false, cl())
        val instance = sdk.getDeclaredField("INSTANCE").get(null) ?: return null
        instance.getter("getImSdkClient")
    }.getOrNull()

    private fun conversationFeed(): Any? = runCatching {
        val client = sdkClient() ?: return null
        val service = client.getter(CONV_MODEL_SERVICE) ?: return null
        service.getter(CONV_LIST_MODEL)
    }.getOrNull()

    private fun conversationFeedFallback(): Any? = runCatching {
        val api = Class.forName(CONV_LIST_API, false, cl())
        val companion = api.getDeclaredField("Companion").get(null) ?: return null
        companion.getter("inst")
    }.getOrNull()

    private fun readConversationList(): List<*>? {
        val direct = conversationFeed()?.getter("getAllConversationSync") as? List<*>
        if (!direct.isNullOrEmpty()) return direct
        val fallback = conversationFeedFallback()?.getter("getAllConversationSync") as? List<*>
        if (!fallback.isNullOrEmpty()) return fallback
        return null
    }

    /** 返回 [{conversationId,name,remarkName,peerUid,isGroup}]，按会话原始顺序。 */
    fun loadContacts(limit: Int = 500): Result<List<JSONObject>> = runCatching {
        val self = currentUserId()
        val list = readConversationList() ?: error("IM 会话列表尚未就绪")
        val pending = mutableListOf<Triple<JSONObject, String, Boolean>>()
        val peers = LinkedHashSet<String>()
        for (conv in list) {
            if (conv == null) continue
            if (pending.size >= limit) break
            val id = conv.getter("getConversationId")?.toString().orEmpty()
            if (id.isBlank()) continue
            val kind = (conv.getter("getConversationType") as? Number)?.toInt() ?: 0
            val isGroup = (conv.getter("isGroupChat") as? Boolean) ?: (kind == 2)

            var name = ""
            val core = conv.getter("getCoreInfo")
            if (core != null) {
                (core.getter("getName") as? String)?.takeIf { it.isNotBlank() }?.let { name = it }
            }
            var peerUid = ""
            if (!isGroup) {
                val members = (conv.getter("getMemberIds") as? List<*>).orEmpty().mapNotNull { it?.toString() }
                peerUid = members.firstOrNull { it != self && it.isNotBlank() && it != "0" }.orEmpty()
                    .ifBlank { members.firstOrNull { it.isNotBlank() && it != "0" }.orEmpty() }
                if (peerUid.isNotBlank()) peers.add(peerUid)
            }
            val row = JSONObject()
                .put("conversationId", id)
                .put("name", name)
                .put("peerUid", peerUid)
                .put("isGroup", isGroup)
            pending += Triple(row, peerUid, isGroup)
        }

        val profiles = SparkUserProfiles.prefetch(peers)
        val out = mutableListOf<JSONObject>()
        var remarkCount = 0
        var nicknameCount = 0
        for ((row, peerUid, isGroup) in pending) {
            if (!isGroup && peerUid.isNotBlank()) {
                val profile = profiles[peerUid]
                if (profile != null) {
                    if (profile.remark.isNotBlank()) {
                        row.put("remarkName", profile.remark)
                        remarkCount++
                    }
                    if (profile.nickname.isNotBlank()) {
                        row.put("name", profile.nickname)
                        nicknameCount++
                    }
                }
            }
            if (!row.has("remarkName")) row.put("remarkName", "")
            out += row
        }
        YLog.info("$TAG: 会话 ${out.size} 条，备注 $remarkCount 条，昵称 $nicknameCount 条，查询 uid ${peers.size} 个")
        out
    }

    private fun resolveConversation(id: String): Any? = runCatching {
        val api = Class.forName(CONV_LIST_API, false, cl())
        val companion = api.getDeclaredField("Companion").get(null) ?: return null
        val inst = companion.getter("inst") ?: return null
        inst.javaClass.methods
            .firstOrNull { it.name == "getConversation" && it.parameterCount == 1 }
            ?.invoke(inst, id)
    }.getOrNull()

    private fun messageUtils(): Any? = runCatching {
        Class.forName(MULTI_INSTANCE_HELPER, false, cl()).methods
            .firstOrNull {
                Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType.name == MESSAGE_UTILS
            }?.invoke(null)
    }.getOrNull()

    /** 发送一条纯文本，成功返回 true。 */
    fun sendText(conversationId: String, text: String, timeoutSec: Long = 15L): Result<Unit> = runCatching {
        if (conversationId.isBlank() || text.isBlank()) error("会话或文案为空")
        if (currentUserId().isNullOrBlank()) error("未登录")

        val conversation = resolveConversation(conversationId) ?: error("会话不存在或未加载")

        val contentClass = Class.forName(TEXT_CONTENT, false, cl())
        val content = contentClass.getDeclaredConstructor().newInstance()
        val setText =
            contentClass.methods.firstOrNull { it.name == "setText" && it.parameterCount == 1 }
        if (setText != null) {
            setText.invoke(content, text)
        } else {
            val textField = fieldsOf(contentClass).values.firstOrNull { f ->
                f.type == String::class.java && f.name.lowercase().let {
                    it == "text" || it == "mtext" || it == "content" || it.contains("text")
                }
            } ?: error("文本 setter 与文本字段均未找到")
            textField.isAccessible = true
            textField.set(content, text)
        }

        val gsonClass = Class.forName(GSON_UTIL, false, cl())
        val gson = gsonClass.getDeclaredField("INSTANCE").get(null) ?: error("Gson 实例未找到")
        val toJson = gsonClass.methods.firstOrNull { it.name == "toJson" && it.parameterCount == 1 }
            ?: error("序列化方法未找到")
        val contentJson = toJson.invoke(gson, content) as String

        val client = sdkClient() ?: error("IM SDK 未就绪")
        val beanService = client.getter("getBeanCreateService") ?: error("Bean 服务未找到")
        val builder = beanService.getter("createMessageBuilder") ?: error("消息构造器未找到")
        val bm = builder.javaClass.methods
        bm.first { it.name == "conversation" && it.parameterCount == 1 }.invoke(builder, conversation)
        bm.first { it.name == "msgType" && it.parameterCount == 1 }.invoke(builder, MSG_TYPE_TEXT)
        bm.first { it.name == "content" && it.parameterCount == 1 }.invoke(builder, contentJson)
        val message = bm.first { it.name == "build" && it.parameterCount == 0 }.invoke(builder)
            ?: error("消息构造失败")

        fieldsOf(message.javaClass)["contentObj"]?.set(message, content)
        fieldsOf(message.javaClass)["contentUpdateFrom"]?.set(message, "message_builder")
        val now = System.currentTimeMillis().toString()
        @Suppress("UNCHECKED_CAST")
        val ext = message.getter("getExt") as? MutableMap<String, String>
        ext?.put("old_client_message_id", now)
        ext?.put("im_client_send_msg_time", now)
        ext?.put("a:ntp_ready", "0")

        val utils = messageUtils() ?: error("发送工具未找到")
        val listenerClass = Class.forName(REQUEST_LISTENER, false, cl())
        val latch = CountDownLatch(1)
        var failure: String? = null
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            listenerClass.classLoader,
            arrayOf(listenerClass),
        ) { _, method, args ->
            when (method.name) {
                "onSuccess" -> Unit
                "onFailure" -> failure = args?.joinToString(" ") ?: "发送失败"
                else -> return@newProxyInstance null
            }
            latch.countDown()
            null
        }
        val send = utils.javaClass.methods.firstOrNull { it.name == "sendMessage" && it.parameterCount == 3 }
            ?: error("发送方法未找到")
        send.invoke(utils, message, HashMap<String, String>(), proxy)
        if (!latch.await(timeoutSec.coerceIn(3, 120), TimeUnit.SECONDS)) error("发送回调超时")
        if (failure != null) error(failure)

        Unit
    }.onFailure { YLog.warn("$TAG: sendText failed: ${it.message}") }
}
