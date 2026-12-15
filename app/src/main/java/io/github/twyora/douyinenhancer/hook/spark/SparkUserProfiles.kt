package io.github.twyora.douyinenhancer.hook.spark

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 从抖音 IM 用户资料仓库查询对方昵称与备注，用于好友列表显示。
 * 全部走反射，不引入额外依赖；查询失败时静默回退到会话自身的名字。
 */
internal object SparkUserProfiles {
    private const val REPO = "com.ss.android.ugc.aweme.im.sdk.core.IMUserRepository"
    private const val IM_USER = "com.ss.android.ugc.aweme.im.service.model.IMUser"
    private const val FUNCTION1 = "kotlin.jvm.functions.Function1"
    private const val UID_FIELD = "LIZ"
    private const val SCENE = "CACHE_DB_NET"
    private const val CALLBACK_TIMEOUT_SEC = 3L
    private const val LOOKUP_TIMEOUT_MS = 5_000L
    private const val CACHE_CAP = 256

    data class Profile(val nickname: String, val remark: String)

    @Volatile
    private var loader: ClassLoader? = null

    fun init(loader: ClassLoader) {
        this.loader = loader
    }

    private data class Chain(
        val repositories: List<Any>,
        val fetchers: List<Method>,
        val requestType: Class<*>,
        val uidFields: List<Field>,
        val sceneField: Field?,
        val uidReader: Method?,
    )

    @Volatile
    private var chain: Chain? = null

    @Volatile
    private var off = false

    private val pool =
        Executors.newFixedThreadPool(6) { runnable ->
            Thread(runnable, "spark-user").apply { isDaemon = true }
        }

    private val cache =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, Profile>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Profile>): Boolean = size > CACHE_CAP
            },
        )

    fun lookup(uid: String): Profile? {
        if (uid.isBlank()) return null
        cache[uid]?.let { return it }
        val link = chain() ?: return null
        for (field in link.uidFields) {
            val found = queryOnce(link, uid, field) ?: continue
            cache[uid] = found
            return found
        }
        return null
    }

    fun prefetch(uids: Collection<String>): Map<String, Profile?> {
        if (uids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Profile?>()
        val futures = uids.distinct().map { it to pool.submit<Profile?> { lookup(it) } }
        for ((uid, future) in futures) {
            out[uid] = runCatching { future.get(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        }
        return out
    }

    private fun queryOnce(link: Chain, uid: String, uidField: Field): Profile? {
        for (fetcher in link.fetchers) {
            for (repository in link.repositories) {
                val request =
                    runCatching {
                        link.requestType.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                    }.getOrNull() ?: continue
                runCatching { uidField.set(request, uid) }
                link.sceneField?.let { scene ->
                    scene.type.enumConstants?.firstOrNull { (it as Enum<*>).name == SCENE }?.let {
                        runCatching { scene.set(request, it) }
                    }
                }
                val user = callFetcher(fetcher, repository, request) ?: continue
                val gotUid = link.uidReader?.let { runCatching { it.invoke(user) as? String }.getOrNull() }
                if (!gotUid.isNullOrBlank() && gotUid != uid) continue
                val nickname = getter(user, "getNickname") as? String ?: ""
                val remark = getter(user, "getRemarkName") as? String ?: ""
                if (nickname.isBlank() && remark.isBlank()) continue
                return Profile(nickname, remark)
            }
        }
        return null
    }

    private fun callFetcher(fetcher: Method, repository: Any, request: Any): Any? {
        val cl = loader ?: return null
        val function1 = runCatching { cl.loadClass(FUNCTION1) }.getOrNull() ?: return null
        val latch = CountDownLatch(1)
        val slot = arrayOfNulls<Any>(1)
        val callback =
            Proxy.newProxyInstance(function1.classLoader, arrayOf(function1)) { _, method, args ->
                if (method.name == "invoke") {
                    slot[0] = args?.firstOrNull { it != null }
                    latch.countDown()
                }
                null
            }
        runCatching { fetcher.invoke(repository, request, callback) }.getOrNull()?.let { return it }
        if (!latch.await(CALLBACK_TIMEOUT_SEC, TimeUnit.SECONDS)) return null
        return slot[0]
    }

    private fun getter(target: Any, name: String): Any? =
        runCatching { target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(target) }.getOrNull()

    private fun fieldsOf(type: Class<*>): Map<String, Field> {
        val out = LinkedHashMap<String, Field>()
        var node: Class<*>? = type
        while (node != null && node != Any::class.java) {
            node.declaredFields.forEach { f ->
                if (!Modifier.isStatic(f.modifiers)) {
                    runCatching { f.isAccessible = true }
                    out.putIfAbsent(f.name, f)
                }
            }
            node = node.superclass
        }
        return out
    }

    private fun chain(): Chain? {
        chain?.let { return it }
        if (off) return null
        synchronized(this) {
            chain?.let { return it }
            if (off) return null
            val built = runCatching { construct() }.getOrNull()
            if (built == null) {
                off = true
                return null
            }
            chain = built
            return built
        }
    }

    private fun construct(): Chain {
        val cl = loader ?: error("classloader 未初始化")
        val repoClass = Class.forName(REPO, false, cl)
        val repositories =
            buildList {
                runCatching { repoClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) }
                    .getOrNull()?.let { add(it) }
                runCatching { repoClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }
                    .getOrNull()?.let { add(it) }
            }
        if (repositories.isEmpty()) error("IMUserRepository 实例获取失败")

        val userClass = Class.forName(IM_USER, false, cl)
        val fetchers =
            (repoClass.declaredMethods + repoClass.methods)
                .distinctBy { it.name to it.parameterTypes.toList() }
                .filter {
                    it.returnType.name == IM_USER && it.parameterCount == 2 && it.parameterTypes[1].name == FUNCTION1
                }
        if (fetchers.isEmpty()) error("IMUserRepository 未找到 (请求, 回调) 形式的查询方法")
        val requestType = fetchers.first().parameterTypes[0]

        val fields = fieldsOf(requestType).values.toList()
        val uidFields = fields.filter { it.type == String::class.java }.sortedBy { if (it.name == UID_FIELD) 0 else 1 }
        if (uidFields.isEmpty()) error("请求参数没有 String 字段")
        val sceneField =
            fields.firstOrNull { field ->
                field.type.isEnum && field.type.enumConstants?.any { (it as Enum<*>).name == SCENE } == true
            }

        return Chain(
            repositories = repositories,
            fetchers = fetchers,
            requestType = requestType,
            uidFields = uidFields,
            sceneField = sceneField,
            uidReader = runCatching { userClass.getMethod("getUid") }.getOrNull(),
        )
    }
}
