package com.mod.oppohealth.musicblacklist

import android.util.ArraySet
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[OppoHealthNoMusicBlacklist]"
        private const val CACHE_FILE_NAME = "oppo_health_mcs_blacklist_hook.properties"

        private val TARGET_PACKAGES = setOf(
            "com.heytap.health",
            "com.heytap.health.international"
        )

        /**
         * 用于在 R8 水平类合并场景下，确认当前实例字段中的 Set 确实是 MCS_Blacklist，
         * 而不是被合并进同一个类的其他业务对象。
         */
        private val KNOWN_DEFAULT_BLACKLIST = setOf(
            "tv.danmaku.bili",
            "com.duowan.kiwi",
            "com.bilibili.app.blue",
            "com.bilibili.app.in",
            "com.coloros.video",
            "com.android.chrome",
            "com.smile.gifmaker",
            "com.kuaishou.nebula"
        )
    }

    private data class HookTarget(
        val className: String,
        val parseConfigMethodName: String,
        val blacklistFieldName: String,
        val initParamTypes: List<String>
    )

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return

        try {
            val target = resolveOrLoadTarget(lpparam)
            if (target == null) {
                log("未能定位到 MCS_Blacklist 目标类，跳过 Hook (process=${lpparam.processName})")
                return
            }
            applyHooks(lpparam.classLoader, target)
        } catch (t: Throwable) {
            log("Hook 初始化异常: ${t.stackTraceToString()}")
        }
    }

    private fun resolveOrLoadTarget(lpparam: XC_LoadPackage.LoadPackageParam): HookTarget? {
        val apkPath = lpparam.appInfo?.sourceDir ?: return null
        val apkFile = File(apkPath)
        val apkSignature = "${apkFile.length()}_${apkFile.lastModified()}"
        val cacheFile = File(File(lpparam.appInfo.dataDir, "cache"), CACHE_FILE_NAME)

        loadFromCache(cacheFile, apkSignature)?.let { cached ->
            log("命中缓存: $cached (process=${lpparam.processName})")
            return cached
        }

        val resolved = resolveWithDexKit(apkPath) ?: return null
        saveToCache(cacheFile, apkSignature, resolved)
        log("DexKit 动态解析成功并已缓存: $resolved (process=${lpparam.processName})")
        return resolved
    }

    private fun resolveWithDexKit(apkPath: String): HookTarget? {
        System.loadLibrary("dexkit")
        DexKitBridge.create(apkPath).use { bridge ->
            // 1. 通过稳定日志/JSON 关键字定位 parseConfigStr(String) 方法
            val parseMethod = bridge.findMethod {
                matcher {
                    usingStrings("MCS_Blacklist", "packageName")
                    paramTypes("java.lang.String")
                    returnType("void")
                }
            }.firstOrNull() ?: bridge.findMethod {
                matcher {
                    usingStrings("MCS_Blacklist")
                    paramTypes("java.lang.String")
                    returnType("void")
                }
            }.firstOrNull()

            if (parseMethod == null) {
                log("DexKit 未找到 MCS_Blacklist 配置解析方法")
                return null
            }

            val className = parseMethod.declaredClassName
            val parseMethodName = parseMethod.methodName

            // 2. 从 parseConfigStr 方法访问的字段中定位黑名单集合字段（当前版本为 rb0.f.j: Object）
            val fieldData = parseMethod.usingFields
                .map { it.field }
                .firstOrNull { field ->
                    field.declaredClassName == className &&
                        field.typeName in setOf(
                            "android.util.ArraySet",
                            "java.lang.Object",
                            "java.util.HashSet",
                            "java.util.Set"
                        )
                }

            if (fieldData == null) {
                log("DexKit 未找到黑名单集合字段 (class=$className, method=$parseMethodName)")
                return null
            }

            // 3. 在同一类中查找初始化黑名单的构造方法（兼容 R8 合并的 <init>(int) 和未合并的 <init>()）
            val initMethod = bridge.findMethod {
                matcher {
                    declaredClass = className
                    name = "<init>"
                    usingStrings("sp_music_transfer")
                }
            }.firstOrNull() ?: bridge.findMethod {
                matcher {
                    declaredClass = className
                    name = "<init>"
                    usingStrings("tv.danmaku.bili")
                }
            }.firstOrNull()

            val initParamTypes = initMethod?.paramTypeNames ?: emptyList()

            return HookTarget(
                className = className,
                parseConfigMethodName = parseMethodName,
                blacklistFieldName = fieldData.fieldName,
                initParamTypes = initParamTypes
            )
        }
    }

    private fun applyHooks(classLoader: ClassLoader, target: HookTarget) {
        val targetClass = XposedHelpers.findClass(target.className, classLoader)

        // Hook 1: 拦截构造方法，在黑名单实例创建后直接替换为永远为空的集合
        val paramClasses = target.initParamTypes.map { resolveJavaType(it, classLoader) }.toTypedArray()
        val hookArgs = arrayOf<Any>(*paramClasses, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val instance = param.thisObject ?: return
                val currentValue = XposedHelpers.getObjectField(instance, target.blacklistFieldName)
                if (isMusicBlacklistSet(currentValue, target.initParamTypes.isEmpty())) {
                    clearBlacklistSet(instance, target.blacklistFieldName, currentValue)
                }
            }
        })
        XposedHelpers.findAndHookConstructor(targetClass, *hookArgs)

        // Hook 2: 拦截云端配置解析方法，防止异步网络请求回填黑名单
        XposedHelpers.findAndHookMethod(
            targetClass,
            target.parseConfigMethodName,
            String::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val instance = param.thisObject
                    if (instance != null) {
                        val currentValue = XposedHelpers.getObjectField(instance, target.blacklistFieldName)
                        if (currentValue is MutableSet<*> && currentValue.isNotEmpty()) {
                            clearBlacklistSet(instance, target.blacklistFieldName, currentValue)
                        }
                    }
                    // 直接跳过服务端黑名单解析
                    param.result = null
                }
            }
        )

        log("Hook 安装完成: ${target.className}#<init>(${target.initParamTypes.joinToString()}) & ${target.parseConfigMethodName}(String)")
    }

    private fun isMusicBlacklistSet(value: Any?, isNoArgConstructor: Boolean): Boolean {
        if (value !is MutableSet<*>) return false
        if (value.isEmpty()) return false
        // 如果是无参构造（未被 R8 合并），直接匹配；如果是带参合并构造，校验是否包含已知默认黑名单包名
        return isNoArgConstructor || value.any { it is String && it in KNOWN_DEFAULT_BLACKLIST }
    }

    private fun clearBlacklistSet(instance: Any, fieldName: String, currentValue: Any?) {
        when (currentValue) {
            is ArraySet<*> -> {
                val size = currentValue.size
                currentValue.clear()
                XposedHelpers.setObjectField(instance, fieldName, ArraySet<String>())
                log("已清除音乐传输黑名单 (原条目数=$size)")
            }
            is MutableSet<*> -> {
                val size = currentValue.size
                currentValue.clear()
                log("已清空音乐传输黑名单 (原条目数=$size)")
            }
        }
    }

    private fun resolveJavaType(typeName: String, classLoader: ClassLoader): Class<*> = when (typeName) {
        "boolean" -> Boolean::class.javaPrimitiveType!!
        "byte" -> Byte::class.javaPrimitiveType!!
        "short" -> Short::class.javaPrimitiveType!!
        "char" -> Char::class.javaPrimitiveType!!
        "int" -> Int::class.javaPrimitiveType!!
        "long" -> Long::class.javaPrimitiveType!!
        "float" -> Float::class.javaPrimitiveType!!
        "double" -> Double::class.javaPrimitiveType!!
        else -> XposedHelpers.findClass(typeName, classLoader)
    }

    private fun loadFromCache(cacheFile: File, apkSignature: String): HookTarget? {
        if (!cacheFile.isFile) return null
        return try {
            val props = Properties()
            FileInputStream(cacheFile).use { props.load(it) }
            if (props.getProperty("apkSignature") != apkSignature) return null
            val className = props.getProperty("className") ?: return null
            val parseMethod = props.getProperty("parseConfigMethodName") ?: return null
            val fieldName = props.getProperty("blacklistFieldName") ?: return null
            val paramsRaw = props.getProperty("initParamTypes").orEmpty()
            val params = if (paramsRaw.isBlank()) emptyList() else paramsRaw.split(",")
            HookTarget(className, parseMethod, fieldName, params)
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveToCache(cacheFile: File, apkSignature: String, target: HookTarget) {
        try {
            cacheFile.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("apkSignature", apkSignature)
                setProperty("className", target.className)
                setProperty("parseConfigMethodName", target.parseConfigMethodName)
                setProperty("blacklistFieldName", target.blacklistFieldName)
                setProperty("initParamTypes", target.initParamTypes.joinToString(","))
            }
            FileOutputStream(cacheFile).use { props.store(it, "MCS_Blacklist DexKit cache") }
        } catch (t: Throwable) {
            log("写入缓存失败（不影响本次生效）: ${t.message}")
        }
    }

    private fun log(msg: String) {
        XposedBridge.log("$TAG $msg")
    }
}
