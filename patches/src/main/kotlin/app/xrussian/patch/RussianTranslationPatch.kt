package app.xrussian.patch

import app.xrussian.dex.*
import app.xrussian.dex.Target
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.patch.*
import app.morphe.patcher.string
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.numberOfParameterRegisters
import app.morphe.patcher.util.p0Register
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction23x

private const val HOOKS = "Lapp/xrussian/translator/TranslationHooks;"
private const val FIELDS = "Lapp/xrussian/translator/TranslationHooks\$SourceFields;"
private const val PLAN = "Lapp/xrussian/translator/TranslationHooks\$DisplayPlan;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val LIST = "Ljava/util/List;"
private const val COMPOSER = "Landroidx/compose/runtime/Composer;"
private const val MODIFIER = "Landroidx/compose/ui/Modifier;"

private class ModelFingerprint(private val anchor: String, private val preferredScope: String) {
    context(_: BytecodePatchContext)
    fun matches(): List<Match> {
        fun fingerprint(scope: String?) = Fingerprint(
            definingClass = scope, name = "toString", returnType = STRING,
            parameters = emptyList(), filters = listOf(string(anchor)),
        )
        // Package scope speeds up current releases, but the semantic label and downstream
        // type/accessor checks also work if the model has moved to another package.
        return fingerprint(preferredScope).matchAllOrNull()
            ?: fingerprint(null).matchAllOrNull().orEmpty()
    }

    context(_: BytecodePatchContext)
    fun requireSingle(label: String): Match = requireExactlyOne(label, matches())
}

private fun model(anchor: String, scope: String = "Lcom/x/models/") = ModelFingerprint(anchor, scope)

context(context: BytecodePatchContext)
private fun Match.fieldForToStringLabel(label: String): FieldReference = translationField(originalMethod, label) { reference ->
    requireExactlyOne("Translation model formatter $reference", context.classDefBy(reference.definingClass).methods.filter { it.toString() == reference.toString() })
}

/** Supported targets share semantic model, presentation and lifecycle contracts. */
val russianTranslationPatch = bytecodePatch(
    name = "Russian post translation",
    description = "Automatically translates loaded original posts into Russian with Google or ChatGPT.",
    default = false,
) {
    availability { installer, _ ->
        if (installer == InstallerType.MOUNT) PatchAvailability.UNAVAILABLE else PatchAvailability.DISABLED
    }
    compatibleWith(Compatibility(name = "X", packageName = "com.twitter.android", apkFileType = ApkFileType.APKM))
    extendWith("extensions/xrt-standalone.mpe")
    dependsOn(translationManifestPatch)
    execute {
        if (packageMetadata.packageName != "com.twitter.android") throw PatchException("This patch requires the original X app package")
        if (classDefByOrNull("Lapp/morphe/extension/newx/translation/TranslationHooks;") != null) {
            throw PatchException("Remove the old X → Русский bundle from this patch selection; it contains the same translator")
        }
        val manifest = translationManifest(fileWorkspace)
        val changes = TranslationEdits(this)
        try {
            with(changes) {
                installTranslation()
                installApplicationInitializer(manifest.applicationType)
            }
            changes.commit()
            manifest.approved = true
        } catch (failure: PatchException) {
            throw PatchException("This X build (${packageMetadata.versionName}) has an unsupported translation layout. ${failure.message}", failure)
        }
    }
}

context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installTranslation() {
        val canonical = model("CanonicalPost(id=").requireSingle("translation canonical post")
        val body = canonical.fieldForToStringLabel(", text=")
        val language = canonical.fieldForToStringLabel(", language=")
        val entities = canonical.fieldForToStringLabel(", entityList=")
        val id = canonical.fieldForToStringLabel("CanonicalPost(id=")
        val range = canonical.fieldForToStringLabel(", displayTextRange=")
        val note = canonical.fieldForToStringLabel(", notePost=")
        val grok = canonical.fieldForToStringLabel(", grokAutoTranslation=")
        if (body.type != STRING || language.type != STRING) throw PatchException("Unsupported original-post text/language contract")
        context.classDefBy(canonical.originalClassDef.type).requirePublicFields(listOf(body, language, entities, id, range, note, grok))
        val rangeModel = model("DisplayTextRange(startIdx=", "Lcom/x/models/text/").requireSingle("translation display range")
        if (range.type != rangeModel.originalClassDef.type) throw PatchException("Post range is not the resolved display-range model")
        val rangeStart = rangeModel.fieldForToStringLabel("DisplayTextRange(startIdx=")
        val rangeEnd = rangeModel.fieldForToStringLabel(", endIdx=")
        if (rangeStart.type != "I" || rangeEnd.type != "I") throw PatchException("Display range requires integer codepoint offsets")
        context.classDefBy(range.type).requirePublicFields(listOf(rangeStart, rangeEnd))
        val entityModel = model("PostEntityList(mentions=", "Lcom/x/models/text/").requireSingle("translation entity list")
        if (entityModel.originalClassDef.type != entities.type) throw PatchException("Post entity list has an unexpected owner")
        val urls = entityModel.fieldForToStringLabel(", urls=")
        if (urls.type != LIST) throw PatchException("Post URLs are not a list")
        context.classDefBy(entities.type).requirePublicFields(listOf(urls))
        val noteModel = model("NotePost(isExpandable=", "Lcom/x/models/notes/").requireSingle("translation note container")
        if (noteModel.originalClassDef.type != note.type) throw PatchException("Original note container does not match canonical field")
        val noteResult = noteModel.fieldForToStringLabel(", noteTweetResult=")
        val expandable = noteModel.fieldForToStringLabel("NotePost(isExpandable=")
        context.classDefBy(note.type).requirePublicFields(listOf(noteResult))
        val fullNote = model("NotePost(postEntityList=", "Lcom/x/models/notes/").requireSingle("translation loaded full note")
        if (fullNote.originalClassDef.superclass != noteResult.type) throw PatchException("Full note is not a note-result capability")
        val fullText = fullNote.fieldForToStringLabel(", text=")
        val fullEntities = fullNote.fieldForToStringLabel("NotePost(postEntityList=")
        if (fullText.type != STRING || fullEntities.type != entities.type) throw PatchException("Full-note text/entity contract changed")
        context.classDefBy(fullNote.originalClassDef.type).requirePublicFields(listOf(fullText, fullEntities))
        val available = requireExactlyOne("Original-post native translation model", model("Available(translation=").matches().filter {
            it.originalClassDef.superclass == grok.type
        })
        val nativeText = available.fieldForToStringLabel("Available(translation=")
        if (nativeText.type != STRING) throw PatchException("Native translated post text is not a string")
        context.classDefBy(available.originalClassDef.type).requirePublicFields(listOf(nativeText))

        bridge("project") { method ->
            move(0, method.p0Register, OBJECT); checkCast(0, canonical.originalClassDef.type)
            newInstance(1, FIELDS); invokeDirect(methodReference("$FIELDS-><init>()V"), 1)
            iget(2, 0, body); iput(2, 1, field("raw", STRING)); iput(2, 1, field("legacy", STRING))
            iget(2, 0, language); iput(2, 1, field("language", STRING))
            iget(2, 0, id); invokeVirtual(methodReference("Ljava/lang/Object;->toString()Ljava/lang/String;"), 2)
            moveResult(2, STRING); iput(2, 1, field("id", STRING))
            iget(2, 0, entities); iput(2, 1, field("entities", OBJECT))
            iget(3, 2, urls); iput(3, 1, field("urls", LIST))
            iget(2, 0, range); ifEqz(2, Target.Local("no_range"))
            iget(3, 2, rangeStart); iput(3, 1, field("start", "I"))
            iget(3, 2, rangeEnd); iput(3, 1, field("end", "I")); goto(Target.Local("range_done"))
            label("no_range"); iget(2, 0, body); invokeVirtual(methodReference("Ljava/lang/String;->length()I"), 2); moveResult(3, "I")
            constInt(4, 0); invokeVirtual(methodReference("Ljava/lang/String;->codePointCount(II)I"), 2, 4, 3); moveResult(3, "I"); iput(3, 1, field("end", "I"))
            label("range_done"); constInt(3, 1); iput(3, 1, field("full", "Z"))
            iget(2, 0, grok); instanceOf(3, 2, available.originalClassDef.type); ifEqz(3, Target.Local("no_alias"))
            checkCast(2, available.originalClassDef.type); iget(3, 2, nativeText); iput(3, 1, field("alias", STRING))
            label("no_alias"); iget(2, 0, note); iput(2, 1, field("note", OBJECT)); ifEqz(2, Target.Local("done"))
            constInt(3, 1); iput(3, 1, field("isLong", "Z")); constInt(3, 0); iput(3, 1, field("full", "Z"))
            iget(2, 2, noteResult); instanceOf(3, 2, fullNote.originalClassDef.type); ifEqz(3, Target.Local("done"))
            checkCast(2, fullNote.originalClassDef.type); iget(4, 2, fullText); iget(5, 2, fullEntities); iget(6, 5, urls)
            invokeStatic(methodReference("$HOOKS->fullNote($FIELDS$STRING$OBJECT$LIST)V"), 1, 4, 5, 6)
            label("done"); returnObject(1)
        }
        val urlModel = model("UrlEntity(displayUrl=", "Lcom/x/models/text/").requireSingle("translation URL entity")
        for ((name, label) in listOf("urlValue" to ", url=", "urlExpanded" to ", expandedUrl=")) {
            val value = urlModel.fieldForToStringLabel(label)
            if (value.type != STRING) throw PatchException("URL entity string representation changed")
            context.classDefBy(urlModel.originalClassDef.type).requirePublicFields(listOf(value))
            bridge(name) { method -> move(0, method.p0Register, OBJECT); checkCast(0, urlModel.originalClassDef.type); iget(0, 0, value); returnObject(0) }
        }
        val rangeConstructor = requireExactlyOne("Display-range two-integer constructor", rangeModel.originalClassDef.methods.filter {
            it.name == "<init>" && it.parameterTypes.map(CharSequence::toString) == listOf("I", "I")
        })
        bridge("makeRange") { method ->
            newInstance(0, range.type); move(1, method.p0Register, "I"); move(2, method.p0Register + 1, "I")
            invokeDirect(rangeConstructor, 0, 1, 2); returnObject(0)
        }
        val emptyConstructor = requireExactlyOne("Entity-list ordinary constructor", entityModel.originalClassDef.methods.filter {
            it.name == "<init>" && it.parameterTypes.isNotEmpty() && it.parameterTypes.all { type -> type == LIST }
        })
        if (emptyConstructor.parameterTypes.size > 8) throw PatchException("Entity-list construction exceeds verified register shape")
        bridge("emptyEntities") {
            newInstance(0, entities.type); invokeStatic(methodReference("Ljava/util/Collections;->emptyList()Ljava/util/List;")); moveResult(1, LIST)
            for (register in 2..emptyConstructor.parameterTypes.size) move(register, 1, LIST)
            invokeDirect(emptyConstructor, *(0..emptyConstructor.parameterTypes.size).toList().toIntArray()); returnObject(0)
        }
        bridge("invokeExpand") { method ->
            move(0, method.p0Register, OBJECT); ifEqz(0, Target.Local("done")); checkCast(0, "Lkotlin/jvm/functions/Function0;")
            invokeInterface(methodReference("Lkotlin/jvm/functions/Function0;->invoke()Ljava/lang/Object;"), 0); label("done"); returnVoid()
        }
        installStateBridges()
        installNativeExpansion(expandable)
        bindAdjustedPost(canonical.originalClassDef.type, id)
        wrapPostRenderer(range.type, entities.type)
        installOpenedPostPriority()
        installTimelineOrder(id.type)

        val owner = context.classDefBy(canonical.originalClassDef.type)
        val constructors = owner.methods.filter { it.name == "<init>" && it.implementation != null }
        if (constructors.isEmpty()) throw PatchException("Canonical post has no constructor to prewarm loaded originals")
        constructors.forEach { original ->
            val constructor = edits.edit(original)
            val returns = constructor.implementation!!.instructions.mapIndexedNotNull { index, instruction -> index.takeIf { instruction.opcode == Opcode.RETURN_VOID } }
            if (returns.isEmpty()) throw PatchException("Canonical-post constructor never reaches a normal return: $constructor")
            returns.sortedDescending().forEach { index ->
                constructor.insertHook(index, relocateBranchTargets = true) {
                    invokeStatic(methodReference("$HOOKS->onCanonical($OBJECT)V"), constructor.p0Register)
                }
            }
        }
}

/** A direct getter or its R8-inlined, null-checked consumer reads share one override. */
context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installNativeExpansion(expandable: FieldReference) {
    val owner = context.classDefBy(expandable.definingClass)
    val existing = owner.methods.filter { it.isNativeExpandableGetter(expandable) }
    if (existing.isNotEmpty()) {
        val original = requireExactlyOne("Native note expansion capability getter", existing)
        val getter = original.withEmptyBody(extraRegisters = 2)
        edits.replace(original, getter)
        getter.insertHook(0, relocateBranchTargets = false) { emitNativeExpansionGetter(expandable, getter.p0Register) }
        return
    }

    val inlineReaders = classDefFlatMap { candidate ->
        if (candidate.type.startsWith("Lcom/x/models/")) emptyList() else candidate.methods.mapNotNull { method ->
            method.inlinedNativeExpandableReads(expandable).takeIf { it.isNotEmpty() }?.let { method to it }
        }
    }
    if (inlineReaders.isEmpty()) throw PatchException("No validated native note expansion consumers for $expandable")
    val bridgeName = "xrussianTranslationNativeExpandable"
    if (owner.methods.any { it.name == bridgeName }) throw PatchException("Native expansion bridge already exists")
    val getter = MutableMethod(ImmutableMethod(
        owner.type, bridgeName, listOf(ImmutableMethodParameter(owner.type, emptySet(), null)), "Z",
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value, emptySet(), emptySet(), MutableMethodImplementation(3),
    ))
    edits.add(getter)
    getter.insertHook(0, relocateBranchTargets = false) { emitNativeExpansionGetter(expandable, 2) }
    for ((original, indexes) in inlineReaders) {
        val method = edits.edit(original)
        for (index in indexes.sortedDescending()) {
            val body = method.implementation!!
            val fieldRead = body.instructions[index] as TwoRegisterInstruction
            // All paths that read the field must consume the same effective Boolean.
            val inserted = method.insertHook(index, relocateBranchTargets = true) {
                invokeStatic(getter, fieldRead.registerB)
                moveResult(fieldRead.registerA, "Z")
            }
            body.removeInstruction(inserted.lastIndex + 1)
        }
    }
}

/**
 * Detail receives its actual navigation identity before loading the conversation. Canonical
 * construction alone cannot distinguish the opened root from its comments or quoted posts.
 * Resolve the abstract identity capability, never an obfuscated route/field/method name.
 */
context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installOpenedPostPriority() {
    val fromResult = model("FromPostResult(clientEventInfo=", "Lcom/x/navigation/")
        .requireSingle("Translation native post-detail result route")
    val route = fromResult.originalClassDef.superclass ?: throw PatchException("Post-detail route has no parent identity capability")
    val routeClass = context.classDefBy(route)
    val identity = requireExactlyOne("Post-detail abstract long identity accessor", routeClass.methods.filter {
        AccessFlags.ABSTRACT.isSet(it.accessFlags) && !AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.parameterTypes.isEmpty() && it.returnType == "J"
    })
    if (!AccessFlags.PUBLIC.isSet(routeClass.accessFlags) || !AccessFlags.PUBLIC.isSet(identity.accessFlags))
        throw PatchException("Post-detail identity capability is not accessible from the extension")
    val detail = Fingerprint(name = "<init>", returnType = "V", filters = listOf(string("inline-composer-slot")),
        custom = { method, _ -> method.parameterTypes.count { it.toString() == route } == 1 &&
            !AccessFlags.STATIC.isSet(method.accessFlags) }).requireSingle("Translation native post-detail controller before prefetch")
    val method = edits.edit(detail.originalMethod)
    val parameterIndex = requireExactlyOne("Post-detail navigation parameter", method.parameterTypes.mapIndexedNotNull { index, type ->
        index.takeIf { type.toString() == route }
    })
    val argument = method.p0Register + 1 + method.parameterTypes.take(parameterIndex).sumOf { if (it == "J" || it == "D") 2 else 1 }
    val body = method.implementation?.instructions?.toList() ?: throw PatchException("Post-detail controller has no body")
    val markers = body.mapIndexedNotNull { index, instruction ->
        index.takeIf { instruction.getReference<StringReference>()?.string == "inline-composer-slot" }
    }
    val marker = requireExactlyOne("Post-detail inline composer slot", markers)
    val aliases = mutableSetOf(argument)
    val receiverAliases = mutableSetOf(method.p0Register)
    val identityReads = mutableListOf<Int>()
    val initializationReads = mutableListOf<Int>()
    val parent = detail.originalClassDef.superclass ?: throw PatchException("Post-detail controller has no superclass")
    body.forEachIndexed { index, instruction ->
        if (instruction.opcode in listOf(Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE) &&
            instruction.getReference<MethodReference>()?.toString() == identity.toString() &&
            instruction.registersUsed.firstOrNull() in aliases) identityReads.add(index)
        val call = instruction.getReference<MethodReference>()
        if (instruction.opcode in listOf(Opcode.INVOKE_DIRECT, Opcode.INVOKE_DIRECT_RANGE) &&
            call?.definingClass == parent && call.name == "<init>" && call.returnType == "V" && call.parameterTypes.isEmpty() &&
            instruction.registersUsed.firstOrNull() in receiverAliases) initializationReads.add(index)
        val move = instruction as? TwoRegisterInstruction
        if (instruction.opcode in listOf(Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16) && move != null) {
            if (move.registerB in aliases) aliases.add(move.registerA) else aliases.remove(move.registerA)
            if (move.registerB in receiverAliases) receiverAliases.add(move.registerA) else receiverAliases.remove(move.registerA)
        } else {
            instruction.destinationRegisterOrNull()?.let { aliases.remove(it); receiverAliases.remove(it) }
        }
    }
    val identityRead = requireExactlyOne("Post-detail route identity consumed by initial conversation request", identityReads)
    if (identityRead <= marker) throw PatchException("Post-detail identity is not consumed after the inline composer slot")
    val initialized = requireExactlyOne("Post-detail controller receiver initialization", initializationReads)
    if (initialized >= marker) throw PatchException("Post-detail controller initializes after the inline composer slot")
    bridge("openedPostId") { bridgeMethod ->
        move(0, bridgeMethod.p0Register, OBJECT); checkCast(0, route)
        invokeVirtual(identity, 0); moveResult(1, "J"); returnWide(1)
    }
    installDetailClose(detail, body)
    // The receiver has completed its native superclass constructor; controller identity scopes
    // the reservation so an obsolete controller for the same post cannot close the new one.
    method.insertHook(index = initialized + 1, relocateBranchTargets = false) {
        invokeStatic(methodReference("$HOOKS->onOpenedPost($OBJECT$OBJECT)V"), method.p0Register, argument)
    }
}

context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installDetailClose(detail: Match, constructor: List<com.android.tools.smali.dexlib2.iface.instruction.Instruction>) {
    val controller = detail.originalClassDef.type
    val calls = constructor.mapNotNull { instruction ->
        instruction.getReference<MethodReference>()?.takeIf { reference ->
            reference.definingClass == controller && reference.returnType == "V" &&
                when (instruction.opcode) {
                    Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> reference.parameterTypes.map(CharSequence::toString) == listOf(controller)
                    Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_DIRECT, Opcode.INVOKE_DIRECT_RANGE ->
                        reference.name != "<init>" && reference.parameterTypes.isEmpty()
                    else -> false
                }
        }
    }.distinctBy(MethodReference::toString)
    val listenerTypes = constructor.mapNotNull { instruction ->
        if (instruction.opcode != Opcode.NEW_INSTANCE) null else instruction.getReference<com.android.tools.smali.dexlib2.iface.reference.TypeReference>()?.type
    }.distinct()
    val callbacks = listenerTypes.flatMap { type ->
        context.classDefByOrNull(type)?.methods?.toList().orEmpty().filter { method ->
            method.name == "onDestroy" && method.parameterTypes.isEmpty() && method.returnType == "V" &&
                AccessFlags.PUBLIC.isSet(method.accessFlags) && !AccessFlags.STATIC.isSet(method.accessFlags) &&
                method.implementation?.instructions?.any { instruction ->
                    calls.any { it.toString() == instruction.getReference<MethodReference>()?.toString() }
                } == true
        }
    }
    val callback = requireExactlyOne("Post-detail native lifecycle destruction callback", callbacks)
    val listener = context.classDefBy(callback.definingClass)
    val listenerContract = requireExactlyOne("Native lifecycle listener interface", listener.interfaces.filter { type ->
        context.classDefBy(type).methods.any { method -> method.name == "onDestroy" && method.parameterTypes.isEmpty() && method.returnType == "V" }
    })
    if (constructor.none { instruction -> instruction.opcode == Opcode.NEW_INSTANCE &&
            instruction.getReference<com.android.tools.smali.dexlib2.iface.reference.TypeReference>()?.type == listener.type } ||
        constructor.none { instruction -> instruction.getReference<MethodReference>()?.let { reference ->
            instruction.opcode in listOf(Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE) &&
                reference.parameterTypes.map(CharSequence::toString) == listOf(listenerContract) && reference.returnType == "V"
        } == true }) throw PatchException("Post-detail lifecycle callback is not registered by its controller")
    val cleanup = requireExactlyOne("Post-detail lifecycle cleanup shared with constructor", calls.filter { call ->
        callback.implementation!!.instructions.any { it.getReference<MethodReference>()?.toString() == call.toString() }
    })
    val cleanupIndex = requireExactlyOne("Post-detail immediate destroyed-state cleanup", constructor.mapIndexedNotNull { index, instruction ->
        index.takeIf { instruction.getReference<MethodReference>()?.toString() == cleanup.toString() }
    })
    val destroyedIndex = requireExactlyOne("Post-detail native DESTROYED state", constructor.mapIndexedNotNull { index, instruction ->
        val reference = instruction.getReference<FieldReference>()
        index.takeIf { instruction.opcode == Opcode.SGET_OBJECT && reference?.name == "DESTROYED" &&
            AccessFlags.ENUM.isSet(context.classDefBy(reference.definingClass).accessFlags) }
    })
    val guard = constructor.getOrNull(destroyedIndex + 1)
    val destroyedRegister = (constructor[destroyedIndex] as? OneRegisterInstruction)?.registerA
    val comparison = guard as? TwoRegisterInstruction
    if (guard?.opcode != Opcode.IF_NE || comparison == null || destroyedRegister !in listOf(comparison.registerA, comparison.registerB) ||
        cleanupIndex != destroyedIndex + 2) throw PatchException("Post-detail cleanup is not guarded by equality with DESTROYED")
    val offsets = mutableListOf<Int>(); var address = 0
    constructor.forEach { offsets.add(address); address += it.codeUnits }
    val skip = offsets.indexOf(offsets[destroyedIndex + 1] + (guard as OffsetInstruction).codeOffset)
    if (skip <= cleanupIndex) throw PatchException("Native non-destroyed lifecycle does not skip immediate cleanup")
    val cleanupMethod = edits.edit(cleanup)
    cleanupMethod.insertHook(index = 0, relocateBranchTargets = false) {
        invokeStatic(methodReference("$HOOKS->onClosedPost($OBJECT)V"), cleanupMethod.p0Register)
    }
}

/** Native ready-state rows are the same ordered list consumed by timeline and detail LazyLists. */
context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installTimelineOrder(identifierType: String) {
    val success = model("Success(timelineType=", "Lcom/x/urt/").requireSingle("Translation ready timeline snapshot")
    val items = success.fieldForToStringLabel(", timelineItems=")
    val listContract = context.classDefBy(items.type)
    if (items.type != LIST && LIST !in listContract.interfaces) throw PatchException("Native ready timeline items are not a list capability")
    context.classDefBy(success.originalClassDef.type).requirePublicFields(listOf(items))
    val timelinePost = model("UrtTimelinePost(postResult=", "Lcom/x/models/timelines/items/")
        .requireSingle("Translation ordered timeline post")
    val result = timelinePost.fieldForToStringLabel("UrtTimelinePost(postResult=")
    val module = model("UrtTimelineModule(innerContent=", "Lcom/x/models/timelines/items/")
        .requireSingle("Translation ordered timeline module")
    val children = module.fieldForToStringLabel("UrtTimelineModule(innerContent=")
    if (children.type != LIST) throw PatchException("Timeline module children are not an ordered list")
    val moduleItem = model("UrtTimelineModuleItem(item=", "Lcom/x/models/timelines/items/")
        .requireSingle("Translation ordered module item")
    val nested = moduleItem.fieldForToStringLabel("UrtTimelineModuleItem(item=")
    if (timelinePost.originalClassDef.interfaces.none { it == nested.type } || module.originalClassDef.interfaces.none { it == nested.type })
        throw PatchException("Module item does not wrap the native timeline-row capability")
    val contextual = model("ContextualPost(canonicalPost=").requireSingle("Translation contextual quote source")
    val quote = contextual.fieldForToStringLabel(", quotedPost=")
    if (quote.type != result.type || contextual.originalClassDef.interfaces.none { it == result.type })
        throw PatchException("Contextual quote does not share the native post-result capability")
    for ((owner, fields) in listOf(timelinePost.originalClassDef.type to listOf(result), module.originalClassDef.type to listOf(children),
        moduleItem.originalClassDef.type to listOf(nested), contextual.originalClassDef.type to listOf(quote)))
        context.classDefBy(owner).requirePublicFields(fields)
    val parents = linkedSetOf<String>()
    fun collect(type: String) {
        if (!parents.add(type)) return
        context.classDefBy(type).interfaces.forEach(::collect)
    }
    collect(result.type)
    val identity = requireExactlyOne("Native post-result identifier accessor", parents.flatMap { type ->
        context.classDefBy(type).methods.filter { it.parameterTypes.isEmpty() && it.returnType == identifierType &&
            AccessFlags.ABSTRACT.isSet(it.accessFlags) && !AccessFlags.STATIC.isSet(it.accessFlags) }
    })
    for (type in listOf(success.originalClassDef.type, timelinePost.originalClassDef.type, module.originalClassDef.type,
        moduleItem.originalClassDef.type, contextual.originalClassDef.type, identity.definingClass))
        if (!AccessFlags.PUBLIC.isSet(context.classDefBy(type).accessFlags)) throw PatchException("Timeline projection owner is not public: $type")
    if (!AccessFlags.PUBLIC.isSet(identity.accessFlags)) throw PatchException("Timeline identifier accessor is not public")
    bridge("timelineItems") { method ->
        move(0, method.p0Register, OBJECT); checkCast(0, success.originalClassDef.type); iget(0, 0, items); returnObject(0)
    }
    bridge("timelineItem") { method ->
        move(0, method.p0Register, OBJECT); instanceOf(1, 0, moduleItem.originalClassDef.type); ifEqz(1, Target.Local("done"))
        checkCast(0, moduleItem.originalClassDef.type); iget(0, 0, nested); label("done"); returnObject(0)
    }
    bridge("timelineChildren") { method ->
        move(0, method.p0Register, OBJECT); instanceOf(1, 0, module.originalClassDef.type); ifEqz(1, Target.Local("none"))
        checkCast(0, module.originalClassDef.type); iget(0, 0, children); returnObject(0)
        label("none"); constInt(0, 0); returnObject(0)
    }
    bridge("timelinePostResult") { method ->
        move(0, method.p0Register, OBJECT); instanceOf(1, 0, timelinePost.originalClassDef.type); ifEqz(1, Target.Local("none"))
        checkCast(0, timelinePost.originalClassDef.type); iget(0, 0, result); returnObject(0)
        label("none"); constInt(0, 0); returnObject(0)
    }
    bridge("postResultId") { method ->
        move(0, method.p0Register, OBJECT); ifEqz(0, Target.Local("none")); checkCast(0, identity.definingClass)
        invokeInterface(identity, 0); moveResult(0, identifierType); ifEqz(0, Target.Local("none"))
        invokeVirtual(methodReference("Ljava/lang/Object;->toString()Ljava/lang/String;"), 0); moveResult(0, STRING); returnObject(0)
        label("none"); constInt(0, 0); returnObject(0)
    }
    bridge("quotedPostResult") { method ->
        move(0, method.p0Register, OBJECT); instanceOf(1, 0, contextual.originalClassDef.type); ifEqz(1, Target.Local("none"))
        checkCast(0, contextual.originalClassDef.type); iget(0, 0, quote); returnObject(0)
        label("none"); constInt(0, 0); returnObject(0)
    }
    val owner = context.classDefBy(success.originalClassDef.type)
    val original = requireExactlyOne("Native ready timeline ordinary constructor", owner.methods.filter { it.name == "<init>" &&
        it.implementation != null && it.parameterTypes.count { type -> type.toString() == items.type } == 1 })
    val constructor = edits.edit(original)
    val returns = constructor.implementation!!.instructions.mapIndexedNotNull { index, instruction -> index.takeIf { instruction.opcode == Opcode.RETURN_VOID } }
    if (returns.isEmpty()) throw PatchException("Native ready snapshot constructor has no normal return")
    returns.sortedDescending().forEach { index ->
        constructor.insertHook(index = index, relocateBranchTargets = true) {
            invokeStatic(methodReference("$HOOKS->onTimelinePublished($OBJECT)V"), constructor.p0Register)
        }
    }
}

context(context: BytecodePatchContext, edits: TranslationEdits)
private fun bindAdjustedPost(canonical: String, id: FieldReference) {
    val contextual = model("ContextualPost(canonicalPost=").requireSingle("Original contextual post")
    val source = contextual.fieldForToStringLabel("ContextualPost(canonicalPost=")
    if (source.type != canonical) throw PatchException("Contextual post does not hold the original canonical post")
    context.classDefBy(contextual.originalClassDef.type).requirePublicFields(listOf(source))
    val adjusted = model("AdjustedPostText(text=", "Lcom/x/urt/items/post/").requireSingle("Adjusted post text")
    val text = adjusted.fieldForToStringLabel("AdjustedPostText(text=")
    val entities = adjusted.fieldForToStringLabel(", entityList=")
    context.classDefBy(adjusted.originalClassDef.type).requirePublicFields(listOf(text, entities))
    bridge("bindAdjusted") { method ->
        move(0, method.p0Register, OBJECT); checkCast(0, contextual.originalClassDef.type); iget(0, 0, source); iget(0, 0, id)
        invokeVirtual(methodReference("Ljava/lang/Object;->toString()Ljava/lang/String;"), 0); moveResult(0, STRING)
        move(3, method.p0Register + 1, OBJECT); checkCast(3, adjusted.originalClassDef.type); iget(1, 3, text); iget(2, 3, entities)
        invokeStatic(methodReference("$HOOKS->indexAdjusted(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V"), 0, 1, 2); returnVoid()
    }
    val builder = Fingerprint(returnType = adjusted.originalClassDef.type,
        custom = { method, _ -> method.name != "<init>" &&
            method.parameterTypes.count { it == contextual.originalClassDef.type } == 1 &&
            method.implementation?.instructions?.any {
                it.opcode == Opcode.NEW_INSTANCE &&
                    it.getReference<com.android.tools.smali.dexlib2.iface.reference.TypeReference>()?.type == adjusted.originalClassDef.type
            } == true }).requireSingle("Original-to-display post adjustment")
    val method = edits.edit(builder.originalMethod)
    val parameter = requireExactlyOne("Adjusted post source parameter", method.parameterTypes.mapIndexedNotNull { index, type -> index.takeIf { type == contextual.originalClassDef.type } })
    val sourceRegister = method.p0Register + (if (AccessFlags.STATIC.isSet(method.accessFlags)) 0 else 1) + method.parameterTypes.take(parameter).sumOf { if (it == "J" || it == "D") 2 else 1 }
    val returns = method.implementation!!.instructions.mapIndexedNotNull { index, instruction -> index.takeIf { instruction.opcode == Opcode.RETURN_OBJECT } }
    if (returns.isEmpty()) throw PatchException("Post adjustment has no result")
    returns.sortedDescending().forEach { index ->
        val result = (method.implementation!!.instructions[index] as OneRegisterInstruction).registerA
        method.insertHook(index, relocateBranchTargets = true) { invokeStatic(methodReference("$HOOKS->bindAdjusted(Ljava/lang/Object;Ljava/lang/Object;)V"), sourceRegister, result) }
    }
}

private fun field(name: String, type: String): FieldReference = ImmutableFieldReference(FIELDS, name, type)
context(context: BytecodePatchContext, edits: TranslationEdits)
private fun bridge(name: String, block: Block.(MutableMethod) -> Unit) {
    val owner = context.classDefBy(HOOKS)
    val original = requireExactlyOne("Required translation bridge '$name'", owner.methods.filter { it.name == name })
    val method = original.withEmptyBody(extraRegisters = 16 + original.numberOfParameterRegisters)
    edits.replace(original, method)
    method.insertHook(0, relocateBranchTargets = false) { block(method) }
}

context(context: BytecodePatchContext, edits: TranslationEdits)
private fun installStateBridges() {
    val state = model("MutableState(value=", "Landroidx/compose/runtime/").requireSingle("translation observable Compose state")
    val constructor = requireExactlyOne("Compose state value/policy constructor", state.originalClassDef.methods.filter {
        it.name == "<init>" && it.parameterTypes.size == 2 && it.parameterTypes[0] == OBJECT && it.parameterTypes[1].startsWith("Landroidx/compose/runtime/")
    })
    val policyContract = context.classDefBy(constructor.parameterTypes[1].toString())
    val equivalence = requireExactlyOne("Compose mutation policy comparison", policyContract.methods.filter {
        AccessFlags.ABSTRACT.isSet(it.accessFlags) && it.returnType == "Z" && it.parameterTypes.map(CharSequence::toString) == listOf(OBJECT, OBJECT)
    })
    val policyType = "Lapp/xrussian/translator/TranslationHooks\$EqualityPolicy;"
    val policy = context.classDefBy(policyType)
    edits.implement(policyType, policyContract.type)
    val comparison = requireExactlyOne("Owned equality policy bridge", policy.methods.filter { it.name == "equivalent" })
    edits.replace(comparison, comparison.cloneMutable(name = equivalence.name))
    val getter = requireExactlyOne("Compose observable state getter", state.originalClassDef.methods.filter { it.name == "getValue" && it.parameterTypes.isEmpty() && it.returnType == OBJECT })
    val setter = requireExactlyOne("Compose observable state setter", state.originalClassDef.methods.filter { it.name == "setValue" && it.parameterTypes.map(CharSequence::toString) == listOf(OBJECT) && it.returnType == "V" })
    bridge("createState") { newInstance(0, state.originalClassDef.type); constString(1, ""); newInstance(2, policyType); invokeDirect(methodReference("$policyType-><init>()V"), 2); invokeDirect(constructor, 0, 1, 2); returnObject(0) }
    bridge("readState") { method -> move(0, method.p0Register, OBJECT); checkCast(0, state.originalClassDef.type); invokeVirtual(getter, 0); moveResult(0, OBJECT); returnObject(0) }
    bridge("writeState") { method -> move(0, method.p0Register, OBJECT); move(1, method.p0Register + 1, STRING); checkCast(0, state.originalClassDef.type); invokeVirtual(setter, 0, 1); returnVoid() }
}

context(context: BytecodePatchContext, edits: TranslationEdits)
private fun wrapPostRenderer(range: String, entities: String) {
    val column = nativePostColumn()
    val divider = nativeHorizontalDivider()
    val padding = nativeHorizontalVerticalPadding()
    val emptyModifier = requireExactlyOne("Divider's empty native Modifier", divider.first.implementation!!.instructions
        .filter { it.opcode == Opcode.SGET_OBJECT }.mapNotNull { it.getReference<FieldReference>() }
        .filter { it.type.startsWith("Landroidx/compose/ui/") && MODIFIER in context.classDefBy(it.type).interfaces }
        .distinctBy(FieldReference::toString))
    val typography = model("TextStyle(color=", "Landroidx/compose/ui/text/").requireSingle("Native Compose text style").originalClassDef.type
    val candidates = classDefFlatMap { owner -> owner.methods.filter { method ->
        val types = method.parameterTypes.map(CharSequence::toString)
        AccessFlags.STATIC.isSet(method.accessFlags) && method.returnType == "V" && types.take(3) == listOf(STRING, range, entities)
            && COMPOSER in types && types.count { it == typography } == 1
            && types.count { it == "Lkotlin/jvm/functions/Function0;" } == 1
    } }
    val original = requireExactlyOne("Native post text/typography composable", candidates)
    val types = original.parameterTypes.map(CharSequence::toString)
    val composerIndex = types.indexOf(COMPOSER)
    val expansionCallbackIndex = types.indexOf("Lkotlin/jvm/functions/Function0;")
    if (types.drop(composerIndex + 1) != listOf("I", "I", "I")) throw PatchException("Unsupported Compose change/default masks for post text: $original")
    // The native entity flags precede the line limit and appended annotation.
    // R8 may move the static renderer to a synthetic owner or add a second flag.
    val modifier = requireExactlyOne("Post text modifier parameter", types.mapIndexedNotNull { index, type -> index.takeIf { type == "Landroidx/compose/ui/Modifier;" } })
    val limitIndex = requireExactlyOne("Post line limit after native entity flags", (modifier + 2 until composerIndex).filter { index ->
        types[index] == "I" && types.subList(modifier + 1, index).all { it == "Z" }
    })
    val suffixIndex = limitIndex + 1
    if (suffixIndex >= composerIndex || !types[suffixIndex].startsWith("Landroidx/compose/ui/text/") ||
        "Ljava/lang/CharSequence;" !in context.classDefBy(types[suffixIndex]).interfaces)
        throw PatchException("Post trailing annotation is not the native AnnotatedString capability")
    val suffixType = types[suffixIndex]
    val textCall = requireExactlyOne("Native post annotated text destination", original.implementation!!.instructions.mapNotNull {
        it.getReference<MethodReference>()?.takeIf { target ->
            val textTypes = target.parameterTypes.map(CharSequence::toString)
            val styleIndex = textTypes.indexOf(typography)
            target.returnType == "V" &&
                textTypes.take(5) == listOf(STRING, "Lkotlin/jvm/functions/Function1;", LIST, MODIFIER, range) &&
                styleIndex > 5 && textTypes.subList(5, styleIndex).all { it == "Z" } &&
                textTypes.drop(styleIndex).take(7) == listOf(typography, "J", "Z", "I", "I", suffixType, "Lkotlin/jvm/functions/Function0;")
        }
    }.distinctBy(MethodReference::toString))
    if (textCall.parameterTypes.count { it == suffixType } != 2 || types.count { it == suffixType } != 2)
        throw PatchException("Native post annotation contract changed: $textCall")
    val untouched = original.cloneMutable(name = "xrussianTranslationOriginalPostText")
    edits.add(untouched)
    // Each native text body owns a Compose restart scope. Its generated callback must re-enter
    // that body, rather than the two-body wrapper (which would duplicate a post on recomposition).
    val restartOwners = original.implementation!!.instructions.mapNotNull { instruction ->
        instruction.getReference<MethodReference>()?.takeIf { it.name == "<init>" }?.definingClass
    }.distinct().filter { type ->
        val candidate = context.classDefBy(type)
        "Lkotlin/jvm/functions/Function2;" in candidate.interfaces && candidate.methods.any { method ->
            method.implementation?.instructions?.any { it.getReference<MethodReference>()?.toString() == original.toString() } == true
        }
    }
    val restartOwner = requireExactlyOne("Native post renderer restart callback", restartOwners)
    val restartOriginal = requireExactlyOne("Native post renderer restart method", context.classDefBy(restartOwner).methods.filter { method ->
        method.implementation?.instructions?.any { it.getReference<MethodReference>()?.toString() == original.toString() } == true
    })
    val restart = edits.edit(restartOriginal)
    val restartBody = restart.implementation ?: throw PatchException("Native text restart callback has no body")
    if (restartBody.tryBlocks.isNotEmpty()) throw PatchException("Native text restart callback has unproven try boundaries")
    val restartCall = requireExactlyOne("Native post renderer restart invocation", restartBody.instructions.mapIndexedNotNull { index, instruction ->
        index.takeIf { instruction.getReference<MethodReference>()?.toString() == original.toString() }
    })
    val restartArguments = restartBody.instructions[restartCall].registersUsed.toIntArray()
    val previousSize = restartBody.instructions.size
    restart.insertHook(restartCall, relocateBranchTargets = true) { invokeStatic(untouched, *restartArguments) }
    restartBody.removeInstruction(restartCall + restartBody.instructions.size - previousSize)
    val wrapper = original.withEmptyBody(extraRegisters = 20)
    edits.replace(original, wrapper)
    var word = wrapper.p0Register
    val parameters = types.map { type -> word.also { word += if (type == "J" || type == "D") 2 else 1 } }
    val arguments = (wrapper.p0Register until word).toList().toIntArray()
    wrapper.insertHook(0, relocateBranchTargets = false) {
        // Our group has one node in a Row as well as in a Column. It also keeps the
        // source's observable state in the caller's composition when no plan is ready.
        move(6, parameters[composerIndex], COMPOSER); checkCast(6, column.node.composerType)
        constInt(0, 0x58525401); invokeVirtual(column.startGroup, 6, 0)
        move(0, parameters[0], STRING); move(1, parameters[2], OBJECT); move(2, parameters[expansionCallbackIndex], OBJECT)
        invokeStatic(methodReference("$HOOKS->beforeDisplay($STRING$OBJECT$OBJECT)$PLAN"), 0, 1, 2); moveResult(4, PLAN)
        ifEqz(4, Target.Local("unchanged"))
        iget(0, 4, ImmutableFieldReference(PLAN, "original", STRING)); move(parameters[0], 0, STRING)
        iget(0, 4, ImmutableFieldReference(PLAN, "range", OBJECT)); checkCast(0, range); move(parameters[1], 0, range)
        iget(0, 4, ImmutableFieldReference(PLAN, "entities", OBJECT)); checkCast(0, entities); move(parameters[2], 0, entities)
        constInt(parameters[limitIndex], Int.MAX_VALUE)
        // The native text annotates its whole body with this expansion callback. Once the
        // full source is known, let the parent's post/detail click receive the first tap.
        constInt(parameters[expansionCallbackIndex], 0)
        // This trailing AnnotatedString contains native Show more. Do not copy it to
        // either already-full body; entity annotations and native typography stay intact.
        constInt(parameters[suffixIndex], 0)
        // Optional Kotlin defaults must not overwrite the explicit expansion/line-limit values.
        move(0, parameters[composerIndex + 3], "I"); constInt(1, (1 shl limitIndex) or (1 shl suffixIndex) or (1 shl expansionCallbackIndex))
        invokeStatic(methodReference("$HOOKS->explicitExpansionDefaults(II)I"), 0, 1); moveResult(0, "I"); move(parameters[composerIndex + 3], 0, "I")
        // Let the native renderer recompute changed values; no synthetic 'unchanged' mask is reused.
        constInt(parameters[composerIndex + 1], 0); constInt(parameters[composerIndex + 2], 0)
        // Layout/weight/padding belongs to the whole pair, once. Kotlin's incoming
        // Modifier default bit is honoured before giving empty modifiers to the children.
        move(7, parameters[modifier], MODIFIER)
        move(0, parameters[composerIndex + 3], "I"); constInt(1, 1 shl modifier)
        add(BuilderInstruction23x(Opcode.AND_INT, 0, 0, 1))
        ifEqz(0, Target.Local("column_modifier")); sget(7, emptyModifier)
        label("column_modifier")
        emitPostColumnStart(column, 7, parameters[composerIndex])
        sget(0, emptyModifier); move(parameters[modifier], 0, MODIFIER)
        invokeStatic(untouched, *arguments)
        iget(5, 4, ImmutableFieldReference(PLAN, "translation", STRING)); invokeVirtual(methodReference("Ljava/lang/String;->isEmpty()Z"), 5); moveResult(0, "Z")
        ifNez(0, Target.Local("column_done"))
        emitPaddedPostDivider(divider.first, divider.second, padding, emptyModifier, parameters[composerIndex])
        move(parameters[0], 5, STRING)
        invokeStatic(methodReference("$HOOKS->fullRange($STRING)$OBJECT"), 5); moveResult(0, OBJECT); checkCast(0, range); move(parameters[1], 0, range)
        invokeStatic(methodReference("$HOOKS->emptyEntities()$OBJECT")); moveResult(0, OBJECT); checkCast(0, entities); move(parameters[2], 0, entities)
        invokeStatic(untouched, *arguments)
        label("column_done")
        move(6, parameters[composerIndex], COMPOSER); checkCast(6, column.node.composerType)
        constInt(0, 1); invokeVirtual(column.endGroup, 6, 0)
        goto(Target.Local("done"))
        label("unchanged"); invokeStatic(untouched, *arguments)
        label("done")
        move(6, parameters[composerIndex], COMPOSER); checkCast(6, column.node.composerType)
        constInt(0, 0); invokeVirtual(column.endGroup, 6, 0)
        returnVoid()
    }
}

internal data class TranslationColumnContainer(
    val node: TranslationColumnNode,
    val policy: FieldReference,
    val startGroup: MethodReference,
    val endGroup: MethodReference,
    val invalidApplier: MethodReference,
)

/** Standard native Column lowering: children retain theme, density, direction and constraints. */
internal fun Block.emitPostColumnStart(column: TranslationColumnContainer, modifierRegister: Int, composerRegister: Int) {
    val node = column.node
    // 4 and 5 hold the immutable display plan/translation and must survive this prefix.
    move(9, modifierRegister, MODIFIER)
    move(6, composerRegister, COMPOSER); checkCast(6, node.composerType)
    sget(7, column.policy)
    iget(10, 6, node.compositeHash)
    invokeStatic(methodReference("Ljava/lang/Long;->hashCode(J)I"), 10, 11); moveResult(10, "I")
    invokeVirtual(node.locals, 6); moveResult(8, node.locals.returnType)
    invokeStatic(node.materialize, 6, 9); moveResult(9, MODIFIER)
    iget(0, 6, node.applier); ifNez(0, Target.Local("column_applier"))
    invokeStatic(column.invalidApplier); constInt(0, 0); throwValue(0)
    label("column_applier")
    invokeVirtual(node.startNode, 6); iget(0, 6, node.inserting)
    ifEqz(0, Target.Local("column_reuse"))
    sget(11, node.nodeFactory); invokeVirtual(node.createNode, 6, 11)
    goto(Target.Local("column_created"))
    label("column_reuse"); invokeVirtual(node.useNode, 6)
    label("column_created")
    sget(11, node.setPolicy); invokeStatic(node.update, 6, 7, 11)
    sget(11, node.setLocals); invokeStatic(node.update, 6, 8, 11)
    invokeStatic(methodReference("Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;"), 10); moveResult(10, OBJECT)
    sget(11, node.setHash); invokeStatic(node.update, 6, 10, 11)
    invokeStatic(node.initNode, 6)
    sget(11, node.setModifier); invokeStatic(node.update, 6, 9, 11)
}

/** Resolve the default vertical policy and an actual native reusable-node data-flow contract. */
context(context: BytecodePatchContext)
private fun nativePostColumn(): TranslationColumnContainer {
    val policy = model("ColumnMeasurePolicy(verticalArrangement=", "Landroidx/compose/foundation/layout/")
        .requireSingle("Native vertical Column measure policy").originalClassDef
    val constructor = requireExactlyOne("Native Column arrangement/alignment constructor", policy.methods.filter {
        it.name == "<init>" && it.parameterTypes.size == 2 &&
            it.parameterTypes[0].startsWith("Landroidx/compose/foundation/layout/") &&
            it.parameterTypes[1].startsWith("Landroidx/compose/ui/")
    })
    val factory = requireExactlyOne("Native remembered Column measure policy", classDefFlatMap { owner ->
        if (!owner.type.startsWith("Landroidx/compose/foundation/layout/")) emptyList() else owner.methods.filter {
            AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == policy.type &&
                it.parameterTypes.map(CharSequence::toString) == constructor.parameterTypes.map(CharSequence::toString) + listOf(COMPOSER, "I")
        }
    })
    val initializer = requireExactlyOne("Native default Column initializer", context.classDefBy(factory.definingClass).methods.filter { it.name == "<clinit>" })
    if (initializer.implementation?.instructions?.count { it.getReference<MethodReference>()?.toString() == constructor.toString() } != 1)
        throw PatchException("Native Column default policy has an unproven initializer")
    val defaultPolicy = requireExactlyOne("Native default top/start Column singleton", initializer.implementation!!.instructions
        .filter { it.opcode == Opcode.SPUT_OBJECT }.mapNotNull { it.getReference<FieldReference>() }.filter { it.type == policy.type })
    val startGroup = requireExactlyOne("Native Column replaceable-group start", factory.implementation!!.instructions.mapNotNull {
        it.getReference<MethodReference>()?.takeIf { call -> call.definingClass.startsWith("Landroidx/compose/runtime/") &&
            call.parameterTypes.map(CharSequence::toString) == listOf("I") && call.returnType == "V" }
    }.distinctBy(MethodReference::toString))
    val endGroup = requireExactlyOne("Native Compose node/group end", factory.implementation!!.instructions.mapNotNull {
        it.getReference<MethodReference>()?.takeIf { call -> call.definingClass == startGroup.definingClass &&
            call.parameterTypes.map(CharSequence::toString) == listOf("Z") && call.returnType == "V" }
    }.distinctBy(MethodReference::toString))
    val node = requireExactlyOne("Native Column reusable-node lowering", classDefFlatMap { owner -> owner.methods.flatMap { method ->
        if (method.implementation?.instructions?.any { it.getReference<MethodReference>()?.toString() == factory.toString() } == true)
            method.inlineColumnNodes(factory) else emptyList()
    } }.distinctBy(TranslationColumnNode::identity))
    if (node.composerType != startGroup.definingClass || COMPOSER !in context.classDefBy(node.composerType).interfaces)
        throw PatchException("Native Column lowering does not use the proven Composer implementation")
    val invalid = Fingerprint(definingClass = "Landroidx/compose/runtime/", returnType = "V", parameters = emptyList(),
        filters = listOf(string("Invalid applier"))).requireSingle("Native invalid-Compose-applier failure").originalMethod
    for (field in listOf(node.setPolicy, node.setLocals, node.setHash, node.setModifier))
        if ("Lkotlin/jvm/functions/Function2;" !in context.classDefBy(field.type).interfaces)
            throw PatchException("Native Column updater is not a Function2 capability: $field")
    if ("Lkotlin/jvm/functions/Function0;" !in context.classDefBy(node.nodeFactory.type).interfaces)
        throw PatchException("Native Column node factory is not a Function0 capability")
    return TranslationColumnContainer(node, defaultPolicy, startGroup, endGroup, invalid)
}

internal fun Block.emitNativeExpansionGetter(expandable: FieldReference, receiverRegister: Int) {
    // Some R8 getters read their boolean into p0 itself; preserve the object first.
    move(0, receiverRegister, OBJECT); iget(1, 0, expandable)
    invokeStatic(methodReference("$HOOKS->nativeExpandable(${OBJECT}Z)Z"), 0, 1)
    moveResult(1, "Z"); returnValue(1)
}

/** The shared post wrapper covers timeline, replies and detail without changing their text styles. */
internal fun Block.emitPaddedPostDivider(
    divider: MethodReference,
    defaultMaskParameter: Int,
    padding: MethodReference,
    emptyModifier: FieldReference,
    composerRegister: Int,
) {
    // Compose padding values are density-independent floats, not raw pixel counts.
    sget(0, emptyModifier); constInt(1, 0); constInt(2, 8f.toRawBits())
    invokeStatic(padding, 0, 1, 2); moveResult(0, MODIFIER)
    var next = 6
    val words = mutableListOf<Int>()
    divider.parameterTypes.forEachIndexed { index, type ->
        words.add(next)
        when (type.toString()) {
            MODIFIER -> move(next, 0, MODIFIER)
            COMPOSER -> move(next, composerRegister, COMPOSER)
            "J" -> { constLong(next, 0); words.add(next + 1) }
            // Keep native thickness/theme defaults, but never reset our padded Modifier.
            "I" -> constInt(next, if (index == defaultMaskParameter) 6 else 0)
            else -> constInt(next, 0)
        }
        next += if (type == "J") 2 else 1
    }
    invokeStatic(divider, *words.toIntArray())
}

context(context: BytecodePatchContext)
private fun nativeHorizontalVerticalPadding(): Method {
    val constructor = requireExactlyOne("Native non-negative four-side padding element", classDefFlatMap { owner ->
        if (!owner.type.startsWith("Landroidx/compose/foundation/layout/") ||
            owner.superclass?.startsWith("Landroidx/compose/ui/node/") != true) emptyList()
        else owner.methods.filter { method ->
            method.name == "<init>" && method.parameterTypes.map(CharSequence::toString) ==
                listOf("F", "F", "F", "F", "Z", "Lkotlin/jvm/functions/Function1;") &&
                method.implementation?.instructions?.any {
                    it.getReference<StringReference>()?.string == "Padding must be non-negative"
                } == true
        }
    })
    return requireExactlyOne("Native horizontal/vertical Modifier padding", classDefFlatMap { owner ->
        if (!owner.type.startsWith("Landroidx/compose/foundation/layout/")) emptyList()
        else owner.methods.filter { it.isHorizontalVerticalPaddingFactory(constructor) }
    })
}

/** Horizontal Canvas divider extracts width from the high 32 bits of DrawScope size. */
context(context: BytecodePatchContext)
private fun nativeHorizontalDivider(): Pair<Method, Int> {
    val candidates = classDefFlatMap { owner ->
        if (!owner.type.startsWith("Landroidx/compose/material3/")) emptyList() else owner.methods.filter { method ->
            val types = method.parameterTypes.map(CharSequence::toString)
            if (!AccessFlags.STATIC.isSet(method.accessFlags) || method.returnType != "V" ||
                types.size != 6 || types.count { it == "F" } != 1 || types.count { it == "J" } != 1 ||
                types.count { it == "I" } != 2 || COMPOSER !in types || "Landroidx/compose/ui/Modifier;" !in types) return@filter false
            method.implementation?.instructions?.any { instruction ->
                val reference = instruction.getReference<MethodReference>()
                if (reference?.name != "<init>" || reference.parameterTypes.map(CharSequence::toString).toSet() != setOf("J", "F")) return@any false
                context.classDefBy(reference.definingClass).methods.any(Method::isHorizontalSeparatorLambda)
            } == true
        }
    }
    val divider = requireExactlyOne("Native horizontal post separator", candidates)
    var register = divider.p0Register
    val intSlots = divider.parameterTypes.mapIndexedNotNull { index, type ->
        val slot = register; register += if (type == "J" || type == "D") 2 else 1
        if (type == "I") index to slot else null
    }
    val defaults = requireExactlyOne("Divider default-mask parameter", intSlots.filter { (_, slot) ->
        divider.implementation!!.instructions.any { it.opcode == Opcode.AND_INT_LIT8 && (it as TwoRegisterInstruction).registerB == slot && (it as WideLiteralInstruction).wideLiteral == 2L }
    }).first
    val defaultRegister = intSlots.single { it.first == defaults }.second
    if (divider.implementation!!.instructions.none {
            it.opcode == Opcode.AND_INT_LIT8 && (it as TwoRegisterInstruction).registerB == defaultRegister &&
                (it as WideLiteralInstruction).wideLiteral == 1L
        }) throw PatchException("Divider no longer exposes the native Modifier default bit")
    return divider to defaults
}
