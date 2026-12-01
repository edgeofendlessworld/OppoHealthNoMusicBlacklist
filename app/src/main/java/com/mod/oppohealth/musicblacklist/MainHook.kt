package com.mod.oppohealth.musicblacklist

import android.media.MediaMetadata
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
        private const val CACHE_SCHEMA_VERSION = "2"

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

    private data class MethodSignature(
        val className: String,
        val methodName: String,
        val paramTypes: List<String>
    )

    private data class HookTarget(
        val blacklistClassName: String?,
        val parseConfigMethodName: String?,
        val blacklistFieldName: String?,
        val initParamTypes: List<String>,
        val isEmptyMetadataMethod: MethodSignature?,
        val createPlayInfoMethod: MethodSignature?
    )

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return

        try {
            val target = resolveOrLoadTarget(lpparam)
            if (target == null) {
                log("未能定位到任何目标方法，跳过 Hook (process=${lpparam.processName})")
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
        val apkSignature = "${apkFile.length()}_${apkFile.lastModified()}_v$CACHE_SCHEMA_VERSION"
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
            // 1. 定位 MCS_Blacklist 类、配置解析方法、黑名单集合字段及构造方法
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

            var blacklistClassName: String? = null
            var parseMethodName: String? = null
            var blacklistFieldName: String? = null
            var initParamTypes: List<String> = emptyList()

            if (parseMethod != null) {
                val cls = parseMethod.declaredClassName
                val fieldData = parseMethod.usingFields
                    .map { it.field }
                    .firstOrNull { field ->
                        field.declaredClassName == cls &&
                            field.typeName in setOf(
                                "android.util.ArraySet",
                                "java.lang.Object",
                                "java.util.HashSet",
                                "java.util.Set"
                            )
                    }
                if (fieldData != null) {
                    blacklistClassName = cls
                    parseMethodName = parseMethod.methodName
                    blacklistFieldName = fieldData.fieldName

                    val initMethod = bridge.findMethod {
                        matcher {
                            declaredClass = cls
                            name = "<init>"
                            usingStrings("sp_music_transfer")
                        }
                    }.firstOrNull() ?: bridge.findMethod {
                        matcher {
                            declaredClass = cls
                            name = "<init>"
                            usingStrings("tv.danmaku.bili")
                        }
                    }.firstOrNull()
                    initParamTypes = initMethod?.paramTypeNames ?: emptyList()
                }
            }

            // 2. 定位 isEmptyMetadata(MediaMetadata): Boolean（当前版本为 music.control.e.c）
            val isEmptyMethod = bridge.findMethod {
                matcher {
                    usingStrings(
                        "android.media.metadata.TITLE",
                        "android.media.metadata.ARTIST",
                        "android.media.metadata.ALBUM"
                    )
                    paramTypes("android.media.MediaMetadata")
                    returnType("boolean")
                }
            }.firstOrNull()?.let {
                MethodSignature(it.declaredClassName, it.methodName, it.paramTypeNames)
            }

            // 3. 定位 createPlayInfo(MediaMetadata, packageName, appName, ...)（当前版本为 music.control.z.c）
            val createPlayInfoMethod = bridge.findMethod {
                matcher {
                    usingStrings(
                        "MCS_SendPresenter",
                        "createPlayInfo duration: ",
                        "android.media.metadata.TITLE"
                    )
                }
            }.firstOrNull { method ->
                val params = method.paramTypeNames
                params.size >= 3 &&
                    params[0] == "android.media.MediaMetadata" &&
                    params[1] == "java.lang.String" &&
                    params[2] == "java.lang.String"
            }?.let {
                MethodSignature(it.declaredClassName, it.methodName, it.paramTypeNames)
            }

            if (blacklistClassName == null && isEmptyMethod == null && createPlayInfoMethod == null) {
                return null
            }

            return HookTarget(
                blacklistClassName = blacklistClassName,
                parseConfigMethodName = parseMethodName,
                blacklistFieldName = blacklistFieldName,
                initParamTypes = initParamTypes,
                isEmptyMetadataMethod = isEmptyMethod,
                createPlayInfoMethod = createPlayInfoMethod
            )
        }
    }

    private fun applyHooks(classLoader: ClassLoader, target: HookTarget) {
        // === 功能 1：清除音乐传输黑名单 ===
        if (target.blacklistClassName != null &&
            target.parseConfigMethodName != null &&
            target.blacklistFieldName != null
        ) {
            val targetClass = XposedHelpers.findClass(target.blacklistClassName, classLoader)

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
                        param.result = null
                    }
                }
            )
            log("黑名单 Hook 安装完成: ${target.blacklistClassName}#<init>(${target.initParamTypes.joinToString()}) & ${target.parseConfigMethodName}(String)")
        }

        // === 功能 2：允许无标题/空元数据音乐控件推送到手表 ===
        target.isEmptyMetadataMethod?.let { sig ->
            val cls = XposedHelpers.findClass(sig.className, classLoader)
            val paramClasses = sig.paramTypes.map { resolveJavaType(it, classLoader) }.toTypedArray()
            XposedHelpers.findAndHookMethod(
                cls,
                sig.methodName,
                *paramClasses,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // 不再因 TITLE/ARTIST/ALBUM 为空而拦截音乐控制推送或清空播放状态
                        param.result = false
                    }
                }
            )
            log("空元数据放行 Hook 安装完成: ${sig.className}#${sig.methodName}(${sig.paramTypes.joinToString()})")
        }

        target.createPlayInfoMethod?.let { sig ->
            val cls = XposedHelpers.findClass(sig.className, classLoader)
            val paramClasses = sig.paramTypes.map { resolveJavaType(it, classLoader) }.toTypedArray()
            XposedHelpers.findAndHookMethod(
                cls,
                sig.methodName,
                *paramClasses,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val metadata = param.args[0] as? MediaMetadata
                        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                        if (title.isNullOrBlank()) {
                            val packageName = (param.args[1] as? String).orEmpty()
                            val appName = (param.args[2] as? String).orEmpty()
                            val fallbackTitle = appName.ifBlank { packageName.ifBlank { "未知媒体" } }

                            val builder = if (metadata != null) {
                                MediaMetadata.Builder(metadata)
                            } else {
                                MediaMetadata.Builder()
                            }
                            builder.putString(MediaMetadata.METADATA_KEY_TITLE, fallbackTitle)
                            val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                            if (artist.isNullOrEmpty()) {
                                builder.putString(MediaMetadata.METADATA_KEY_ARTIST, " ")
                            }
                            param.args[0] = builder.build()
                        }
                    }
                }
            )
            log("无标题兜底 Hook 安装完成: ${sig.className}#${sig.methodName}(${sig.paramTypes.joinToString()})")
        }
    }

    private fun isMusicBlacklistSet(value: Any?, isNoArgConstructor: Boolean): Boolean {
        if (value !is MutableSet<*>) return false
        if (value.isEmpty()) return false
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

    private fun encodeMethod(sig: MethodSignature?): String {
        if (sig == null) return ""
        return "${sig.className}|${sig.methodName}|${sig.paramTypes.joinToString(",")}"
    }

    private fun decodeMethod(raw: String?): MethodSignature? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split("|")
        if (parts.size < 2) return null
        val params = if (parts.size >= 3 && parts[2].isNotBlank()) parts[2].split(",") else emptyList()
        return MethodSignature(parts[0], parts[1], params)
    }

    private fun loadFromCache(cacheFile: File, apkSignature: String): HookTarget? {
        if (!cacheFile.isFile) return null
        return try {
            val props = Properties()
            FileInputStream(cacheFile).use { props.load(it) }
            if (props.getProperty("apkSignature") != apkSignature) return null
            val blacklistClass = props.getProperty("blacklistClassName")?.ifBlank { null }
            val parseMethod = props.getProperty("parseConfigMethodName")?.ifBlank { null }
            val fieldName = props.getProperty("blacklistFieldName")?.ifBlank { null }
            val paramsRaw = props.getProperty("initParamTypes").orEmpty()
            val params = if (paramsRaw.isBlank()) emptyList() else paramsRaw.split(",")
            val isEmptySig = decodeMethod(props.getProperty("isEmptyMetadataMethod"))
            val createPlayInfoSig = decodeMethod(props.getProperty("createPlayInfoMethod"))
            if (blacklistClass == null && isEmptySig == null && createPlayInfoSig == null) return null
            HookTarget(blacklistClass, parseMethod, fieldName, params, isEmptySig, createPlayInfoSig)
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveToCache(cacheFile: File, apkSignature: String, target: HookTarget) {
        try {
            cacheFile.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("apkSignature", apkSignature)
                setProperty("blacklistClassName", target.blacklistClassName.orEmpty())
                setProperty("parseConfigMethodName", target.parseConfigMethodName.orEmpty())
                setProperty("blacklistFieldName", target.blacklistFieldName.orEmpty())
                setProperty("initParamTypes", target.initParamTypes.joinToString(","))
                setProperty("isEmptyMetadataMethod", encodeMethod(target.isEmptyMetadataMethod))
                setProperty("createPlayInfoMethod", encodeMethod(target.createPlayInfoMethod))
            }
            FileOutputStream(cacheFile).use { props.store(it, "MCS_Blacklist & Metadata DexKit cache") }
        } catch (t: Throwable) {
            log("写入缓存失败（不影响本次生效）: ${t.message}")
        }
    }

    private fun log(msg: String) {
        XposedBridge.log("$TAG $msg")
    }
}
