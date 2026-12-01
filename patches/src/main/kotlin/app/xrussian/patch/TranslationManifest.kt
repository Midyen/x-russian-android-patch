package app.xrussian.patch

import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.util.p0Register
import app.xrussian.dex.insertHook
import app.xrussian.dex.methodReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import org.w3c.dom.Element
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

private const val ANDROID = "http://schemas.android.com/apk/res/android"
private const val MANIFEST = "AndroidManifest.xml"
private const val LAUNCHER = "app.xrussian.translator.LauncherActivity"
private const val AUTH = "app.xrussian.translator.AuthKeepAlive"
private const val APPLICATION = "Landroid/app/Application;"
private const val INIT = "Lapp/xrussian/translator/TranslationHooks;->initialize(Landroid/content/Context;)V"

internal class TranslationManifest(val applicationType: String, var approved: Boolean = false)

private val plans = Collections.synchronizedMap(WeakHashMap<File, TranslationManifest>())

internal fun translationManifest(workspace: File): TranslationManifest = plans[workspace]
    ?: throw PatchException("X manifest was not available for translation")

internal val translationManifestPatch = resourcePatch {
    execute {
        plans.remove(fileWorkspace)
        // Reading via the stream form avoids rewriting the manifest during preflight.
        get(MANIFEST).inputStream().use { input ->
            document(input).use { document ->
                val root = document.documentElement
                val application = root.children("application").singleOrNull() ?: throw PatchException("Expected one application in the X manifest")
                requireOriginalManifest(application)
                val appName = application.getAttributeNS(ANDROID, "name")
                val hostPackage = root.getAttribute("package")
                if (appName.isBlank() || hostPackage.isBlank()) throw PatchException("X manifest does not declare a host Application class")
                val className = when {
                    appName.startsWith('.') -> hostPackage + appName
                    '.' !in appName -> "$hostPackage.$appName"
                    else -> appName
                }
                if (!className.matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) throw PatchException("X Application descriptor is invalid")
                plans[fileWorkspace] = TranslationManifest("L${className.replace('.', '/')};")
            }
        }
    }
    finalize {
        if (plans.remove(fileWorkspace)?.approved != true) return@finalize
        document(MANIFEST).use { document ->
            val root = document.documentElement
            val application = root.children("application").singleOrNull() ?: throw PatchException("Expected one application in the final X manifest")
            requireOriginalManifest(application)
            val permissions = root.children("uses-permission").mapTo(hashSetOf()) { it.getAttributeNS(ANDROID, "name") }
            for (name in listOf("INTERNET", "ACCESS_NETWORK_STATE", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC")) {
                val permission = "android.permission.$name"
                if (permission !in permissions) root.insertBefore(document.createElement("uses-permission").apply {
                    android("name", permission)
                }, application)
            }
            application.appendChild(document.createElement("activity").apply {
                android("name", LAUNCHER)
                android("label", "X → Русский")
                android("exported", "true")
                android("excludeFromRecents", "true")
                android("taskAffinity", "")
                appendChild(document.createElement("intent-filter").apply {
                    appendChild(document.createElement("action").apply { android("name", "android.intent.action.MAIN") })
                    appendChild(document.createElement("category").apply { android("name", "android.intent.category.LAUNCHER") })
                })
            })
            application.appendChild(document.createElement("service").apply {
                android("name", AUTH)
                android("exported", "false")
                android("foregroundServiceType", "dataSync")
                android("stopWithTask", "true")
            })
        }
    }
}

private fun requireOriginalManifest(application: Element) {
    if (application.children("activity").any { it.getAttributeNS(ANDROID, "name") == LAUNCHER } ||
        application.children("service").any { it.getAttributeNS(ANDROID, "name") == AUTH }) {
        throw PatchException("X already contains this translator. Use the original APK or APKM")
    }
}

private fun Element.android(name: String, value: String) = setAttributeNS(ANDROID, "android:$name", value)

private fun Element.children(tag: String) = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    .filter { it.tagName == tag }

context(context: BytecodePatchContext, edits: TranslationEdits)
internal fun installApplicationInitializer(applicationType: String) {
    val inheritance = mutableListOf<com.android.tools.smali.dexlib2.iface.ClassDef>()
    var type = applicationType
    while (type != APPLICATION) {
        if (inheritance.size >= 24 || inheritance.any { it.type == type }) throw PatchException("Cyclic or unsupported X Application inheritance")
        val owner = context.classDefByOrNull(type) ?: throw PatchException("X Application class $type is absent")
        inheritance += owner
        type = owner.superclass ?: throw PatchException("X manifest does not point to an Android Application")
    }
    val application = inheritance.firstOrNull() ?: throw PatchException("Expected a host-owned Android Application")
    fun com.android.tools.smali.dexlib2.iface.ClassDef.onCreate() = methods.singleOrNull {
        it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V"
    }
    val declared = application.onCreate()
    if (declared != null) {
        if (declared.implementation == null || !AccessFlags.PUBLIC.isSet(declared.accessFlags) || AccessFlags.STATIC.isSet(declared.accessFlags)) {
            throw PatchException("Unsupported host Application.onCreate contract")
        }
        val method = edits.edit(declared)
        // Android has already attached the application's base context before dispatching onCreate.
        method.insertHook(0, relocateBranchTargets = false) { invokeStatic(methodReference(INIT), method.p0Register) }
        return
    }
    val inherited = inheritance.drop(1).firstNotNullOfOrNull { it.onCreate() }
    if (inherited != null && (inherited.implementation == null || AccessFlags.FINAL.isSet(inherited.accessFlags) ||
        !AccessFlags.PUBLIC.isSet(inherited.accessFlags) || AccessFlags.STATIC.isSet(inherited.accessFlags))) {
        throw PatchException("X inherits an onCreate method which cannot be overridden safely")
    }
    val parent = application.superclass!!
    val method = MutableMethod(ImmutableMethod(applicationType, "onCreate", emptyList(), "V", AccessFlags.PUBLIC.value,
        emptySet(), emptySet(), MutableMethodImplementation(1)))
    method.insertHook(0, relocateBranchTargets = false) {
        invokeStatic(methodReference(INIT), 0)
        invokeSuper(methodReference("$parent->onCreate()V"), 0)
        returnVoid()
    }
    edits.add(method)
}
