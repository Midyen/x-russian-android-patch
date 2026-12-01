package app.xrussian.patch

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.AccessFlags

private class TextBuilder { val tokens = mutableListOf<Any?>() }

/** References proven by a real inline Column, never by obfuscated method or field names. */
internal data class TranslationColumnNode(
    val composerType: String,
    val applier: FieldReference,
    val inserting: FieldReference,
    val compositeHash: FieldReference,
    val locals: MethodReference,
    val materialize: MethodReference,
    val startNode: MethodReference,
    val createNode: MethodReference,
    val useNode: MethodReference,
    val nodeFactory: FieldReference,
    val update: MethodReference,
    val setPolicy: FieldReference,
    val setLocals: FieldReference,
    val setHash: FieldReference,
    val setModifier: FieldReference,
    val initNode: MethodReference,
) {
    fun identity() = listOf(composerType, applier, inserting, compositeHash, locals, materialize,
        startNode, createNode, useNode, nodeFactory, update, setPolicy, setLocals, setHash,
        setModifier, initNode).joinToString("|")
}

private data class ColumnValue(val call: MethodReference, val arguments: List<Any?>)
private data class ColumnRead(val field: FieldReference, val receiver: Any?)
private data class ColumnStatic(val field: FieldReference)
private object ColumnComposer
private object ColumnPolicy

/**
 * Follow only the lowering between a resolved Column policy and its four Updater bindings.
 * The create/use branch is checked against its actual bytecode destinations. A Row, a Box,
 * swapped setters, or a modifier from another composer cannot supply this contract.
 */
internal fun Method.inlineColumnNodes(factory: MethodReference): List<TranslationColumnNode> {
    val body = implementation ?: return emptyList()
    if (body.tryBlocks.isNotEmpty()) return emptyList()
    val code = body.instructions.toList()
    val addresses = mutableListOf<Int>(); var address = 0
    code.forEach { addresses.add(address); address += it.codeUnits }
    fun target(index: Int): Int? = (code[index] as? OffsetInstruction)?.let {
        addresses.indexOf(addresses[index] + it.codeOffset).takeIf { destination -> destination >= 0 }
    }
    return code.indices.mapNotNull { policyIndex ->
        if (code[policyIndex].getReference<MethodReference>()?.toString() != factory.toString() ||
            policyIndex + 1 >= code.size || code[policyIndex + 1].opcode != Opcode.MOVE_RESULT_OBJECT) return@mapNotNull null
        val operands = code[policyIndex].registersUsed
        if (operands.size != 4) return@mapNotNull null
        val values = mutableMapOf<Int, Any?>(operands[2] to ColumnComposer)
        values[(code[policyIndex + 1] as OneRegisterInstruction).registerA] = ColumnPolicy
        var result: Any? = null
        var applier: FieldReference? = null; var inserting: FieldReference? = null
        var hash: FieldReference? = null; var locals: MethodReference? = null
        var materialize: MethodReference? = null; var start: MethodReference? = null
        var create: MethodReference? = null; var use: MethodReference? = null
        var constructor: FieldReference? = null; var update: MethodReference? = null
        var init: MethodReference? = null; var insertingRead = -1; var createIndex = -1
        val bindings = linkedMapOf<String, FieldReference>()
        var complete: TranslationColumnNode? = null
        for (index in policyIndex + 2 until minOf(code.size, policyIndex + 90)) {
            val instruction = code[index]
            val one = instruction as? OneRegisterInstruction; val two = instruction as? TwoRegisterInstruction
            val reference = instruction.getReference<MethodReference>()
            when {
                instruction.opcode == Opcode.CHECK_CAST -> Unit
                instruction.opcode == Opcode.SGET_OBJECT -> values[one!!.registerA] = ColumnStatic(instruction.getReference<FieldReference>()!!)
                instruction.opcode in listOf(Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN, Opcode.IGET_WIDE) -> {
                    val field = instruction.getReference<FieldReference>()!!
                    val receiver = values[two!!.registerB]
                    values[two.registerA] = ColumnRead(field, receiver)
                    if (receiver === ColumnComposer) when (field.type) {
                        "Z" -> { inserting = field; insertingRead = index }
                        "J" -> hash = field
                        else -> if (field.type.startsWith("Landroidx/compose/runtime/")) applier = field
                    }
                }
                instruction.opcode.name.startsWith("move-result") -> values[one!!.registerA] = result
                instruction.opcode.name.startsWith("move") && two != null -> values[two.registerA] = values[two.registerB]
                reference != null && instruction.opcode.name.startsWith("invoke") -> {
                    val args = instruction.registersUsed.map { values[it] }
                    result = ColumnValue(reference, args)
                    val types = reference.parameterTypes.map(CharSequence::toString)
                    if (args.firstOrNull() === ColumnComposer && reference.definingClass.startsWith("Landroidx/compose/runtime/")) {
                        if (types.isEmpty() && reference.returnType.startsWith("Landroidx/compose/runtime/")) locals = reference
                        if (types.isEmpty() && reference.returnType == "V" && insertingRead < 0) start = reference
                        if (types == listOf("Lkotlin/jvm/functions/Function0;") && reference.returnType == "V") {
                            create = reference; constructor = (args.getOrNull(1) as? ColumnStatic)?.field; createIndex = index
                        }
                        if (types.isEmpty() && reference.returnType == "V" && createIndex >= 0 && index > createIndex) use = reference
                    }
                    if (types == listOf("Landroidx/compose/runtime/Composer;", "Landroidx/compose/ui/Modifier;") &&
                        reference.returnType == "Landroidx/compose/ui/Modifier;" && args.firstOrNull() === ColumnComposer)
                        materialize = reference
                    if (types == listOf("Landroidx/compose/runtime/Composer;", "Ljava/lang/Object;", "Lkotlin/jvm/functions/Function2;") &&
                        reference.returnType == "V" && args.firstOrNull() === ColumnComposer) {
                        val setter = (args.getOrNull(2) as? ColumnStatic)?.field ?: break
                        val value = args.getOrNull(1)
                        val role = when {
                            value === ColumnPolicy -> "policy"
                            value is ColumnValue && value.call.toString() == locals?.toString() -> "locals"
                            value is ColumnValue && value.call.toString() == materialize?.toString() -> "modifier"
                            value is ColumnValue && value.call.toString() == "Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;" &&
                                (value.arguments.singleOrNull() as? ColumnValue)?.let { boxed ->
                                    boxed.call.toString() == "Ljava/lang/Long;->hashCode(J)I" &&
                                        (boxed.arguments.firstOrNull() as? ColumnRead)?.let { read ->
                                            read.receiver === ColumnComposer && read.field.toString() == hash?.toString()
                                        } == true
                                } == true -> "hash"
                            else -> break
                        }
                        if (bindings.containsKey(role) || update != null && update.toString() != reference.toString()) break
                        update = reference; bindings[role] = setter
                        if (role == "modifier") {
                            if (bindings.keys.toList() != listOf("policy", "locals", "hash", "modifier") ||
                                listOf(applier, inserting, hash, locals, materialize, start, create, use, constructor, update, init).any { it == null }) break
                            // The boolean must choose exactly createNode or useNode before any Updater.
                            val branch = (insertingRead + 1 until createIndex).filter { at ->
                                code[at].opcode == Opcode.IF_EQZ &&
                                    (code[at] as OneRegisterInstruction).registerA == (code[insertingRead] as OneRegisterInstruction).registerA
                            }.singleOrNull() ?: break
                            val reuseIndex = target(branch) ?: break
                            if (code[reuseIndex].getReference<MethodReference>()?.toString() != use!!.toString() ||
                                createIndex + 1 >= code.size || code[createIndex + 1].opcode !in listOf(Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32) ||
                                target(createIndex + 1) != reuseIndex + 1 || start!!.definingClass != inserting!!.definingClass ||
                                applier!!.definingClass != start!!.definingClass || hash!!.definingClass != start!!.definingClass) break
                            complete = TranslationColumnNode(start!!.definingClass, applier!!, inserting!!, hash!!,
                                locals!!, materialize!!, start!!, create!!, use!!, constructor!!, update!!,
                                bindings.getValue("policy"), bindings.getValue("locals"), bindings.getValue("hash"),
                                bindings.getValue("modifier"), init!!)
                            break
                        }
                    } else if (bindings.keys.toList() == listOf("policy", "locals", "hash") &&
                        types == listOf("Landroidx/compose/runtime/Composer;") && reference.returnType == "V" &&
                        args.singleOrNull() === ColumnComposer) init = reference
                }
                else -> instruction.destinationRegisterOrNull()?.let { values.remove(it) }
            }
        }
        complete
    }
}

/** Only a proven direct boolean capability getter may be replaced; no other note code is touched. */
internal fun Method.isNativeExpandableGetter(field: FieldReference): Boolean {
    if (!AccessFlags.PUBLIC.isSet(accessFlags) || AccessFlags.STATIC.isSet(accessFlags) ||
        parameterTypes.isNotEmpty() || returnType != "Z" || definingClass != field.definingClass || field.type != "Z") return false
    val body = implementation ?: return false
    if (body.tryBlocks.isNotEmpty()) return false
    val code = body.instructions.toList()
    if (code.size != 2 || code[0].opcode != Opcode.IGET_BOOLEAN || code[1].opcode != Opcode.RETURN ||
        code[0].getReference<FieldReference>()?.toString() != field.toString()) return false
    val read = code[0] as TwoRegisterInstruction
    return read.registerB == p0Register && read.registerA == (code[1] as OneRegisterInstruction).registerA
}

/** The inlined read consumes the same NotePost returned by a null-checked native getter. */
internal fun Method.inlinedNativeExpandableReads(field: FieldReference): List<Int> {
    val code = implementation?.instructions?.toList() ?: return emptyList()
    return code.indices.mapNotNull { index ->
        val read = code[index] as? TwoRegisterInstruction ?: return@mapNotNull null
        if (read.opcode != Opcode.IGET_BOOLEAN || read.getReference<FieldReference>()?.toString() != field.toString()) return@mapNotNull null
        val guard = code.getOrNull(index - 1) ?: return@mapNotNull null
        val value = code.getOrNull(index - 2) ?: return@mapNotNull null
        val origin = code.getOrNull(index - 3) ?: return@mapNotNull null
        if (guard.opcode != Opcode.IF_EQZ || (guard as OneRegisterInstruction).registerA != read.registerB ||
            (guard as OffsetInstruction).codeOffset <= guard.codeUnits ||
            value.opcode != Opcode.MOVE_RESULT_OBJECT || (value as OneRegisterInstruction).registerA != read.registerB ||
            origin.opcode !in listOf(Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE) ||
            origin.getReference<MethodReference>()?.returnType != field.definingClass) return@mapNotNull null
        index
    }
}

/** Prove horizontal/vertical padding from repeated constructor operands, rather than R8 names. */
internal fun Method.isHorizontalVerticalPaddingFactory(paddingConstructor: MethodReference): Boolean {
    val modifier = "Landroidx/compose/ui/Modifier;"
    if (!AccessFlags.STATIC.isSet(accessFlags) || !AccessFlags.PUBLIC.isSet(accessFlags) ||
        returnType != modifier || parameterTypes.map(CharSequence::toString) != listOf(modifier, "F", "F")) return false
    val code = implementation?.instructions?.toList() ?: return false
    if (code.any { it is OffsetInstruction } || code.size < 4) return false
    val constructors = code.indices.filter { index ->
        code[index].getReference<MethodReference>()?.toString() == paddingConstructor.toString()
    }
    if (constructors.size != 1) return false
    val index = constructors.single()
    val operands = code[index].registersUsed
    if (operands.size != 7 ||
        operands.subList(1, 5).map { code.parameterOrigin(index, it) } !=
        listOf(p0Register + 1, p0Register + 2, p0Register + 1, p0Register + 2) ||
        code.resolveIntegerLiteralOnCurrentPath(index, operands[5]) != 1) return false
    val chain = code[code.size - 3]
    val reference = chain.getReference<MethodReference>() ?: return false
    if (reference.definingClass != modifier || reference.returnType != modifier ||
        reference.parameterTypes.map(CharSequence::toString) != listOf(modifier) ||
        chain.opcode !in listOf(Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE)) return false
    val chainOperands = chain.registersUsed
    if (chainOperands.size != 2 || code.parameterOrigin(code.size - 3, chainOperands[0]) != p0Register ||
        chainOperands[1] != operands[0] || code[code.size - 2].opcode != Opcode.MOVE_RESULT_OBJECT ||
        code.last().opcode != Opcode.RETURN_OBJECT) return false
    return (code[code.size - 2] as OneRegisterInstruction).registerA ==
        (code.last() as OneRegisterInstruction).registerA
}

/** An unmodified parameter may be moved into the constructor's consecutive operand run. */
private fun List<Instruction>.parameterOrigin(before: Int, initial: Int): Int? {
    var register = initial
    for (index in before - 1 downTo 0) {
        val instruction = this[index]
        if (instruction.destinationRegisterOrNull() != register) continue
        if (instruction.opcode !in listOf(Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16,
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16)) return null
        register = (instruction as TwoRegisterInstruction).registerB
    }
    return register
}

/** A straight Canvas lambda draws against width; a merged switch requires its own adapter. */
internal fun Method.isHorizontalSeparatorLambda(): Boolean {
    if (name != "invoke") return false
    val code = implementation?.instructions?.toList() ?: return false
    if (code.any { it is OffsetInstruction }) return false
    return code.indices.any { index ->
        if (index + 4 >= code.size || code[index].getReference<MethodReference>()?.let {
            it.definingClass.startsWith("Landroidx/compose/ui/graphics/drawscope/") && it.parameterTypes.isEmpty() && it.returnType == "J"
        } != true || code[index + 1].opcode != Opcode.MOVE_RESULT_WIDE) return@any false
        val sizeRegister = (code[index + 1] as OneRegisterInstruction).registerA
        var shiftIndex = index + 2
        val precedingConstant = code[shiftIndex]
        if (precedingConstant.opcode in listOf(Opcode.CONST_16, Opcode.CONST) &&
            (precedingConstant as WideLiteralInstruction).wideLiteral == 32L) {
            val destination = (precedingConstant as OneRegisterInstruction).registerA
            if (destination == sizeRegister || destination == sizeRegister + 1) return@any false
            shiftIndex++
        }
        val shift = code.getOrNull(shiftIndex) ?: return@any false
        val operands = shift as? TwoRegisterInstruction ?: return@any false
        val shiftAmount = when (shift.opcode) {
            Opcode.SHR_LONG_2ADDR -> operands.registerB
            Opcode.SHR_LONG -> (shift as ThreeRegisterInstruction).registerC
            else -> return@any false
        }
        val shiftSource = if (shift.opcode == Opcode.SHR_LONG_2ADDR) operands.registerA else operands.registerB
        val narrow = code.getOrNull(shiftIndex + 1) as? TwoRegisterInstruction ?: return@any false
        val decode = code.getOrNull(shiftIndex + 2) ?: return@any false
        shiftSource == sizeRegister && narrow.opcode == Opcode.LONG_TO_INT && narrow.registerB == operands.registerA &&
            decode.getReference<MethodReference>()?.toString() == "Ljava/lang/Float;->intBitsToFloat(I)F" &&
            decode.registersUsed == listOf(narrow.registerA) &&
            code.resolveIntegerLiteralOnCurrentPath(shiftIndex, shiftAmount) == 32
    }
}

/** Interpret only StringBuilder data flow; no app code or reflection runs during patching. */
internal fun translationField(method: Method, label: String, helperLookup: (MethodReference) -> Method): FieldReference {
    val builders = mutableListOf<TextBuilder>()
    var budget = 4096
    fun evaluate(target: Method, arguments: List<Any?>, depth: Int): Any? {
        if (depth > 6) throw PatchException("Model formatter helper nesting exceeds its verified bound")
        val code = target.implementation?.instructions?.toList() ?: throw PatchException("Model formatter has no body: $target")
        if (code.any { it is OffsetInstruction }) throw PatchException("Model formatter has unproven branching: $target")
        val values = mutableMapOf<Int, Any?>()
        var slot = target.p0Register
        arguments.forEach { values[slot++] = it }
        var result: Any? = null
        for (instruction in code) {
            if (--budget < 0) throw PatchException("Model formatter exceeds its verified bound")
            val one = instruction as? OneRegisterInstruction
            val two = instruction as? TwoRegisterInstruction
            val opcode = instruction.opcode.name.lowercase().replace('_', '-')
            when {
                instruction.opcode == Opcode.CONST_STRING || instruction.opcode == Opcode.CONST_STRING_JUMBO -> values[one!!.registerA] = instruction.getReference<StringReference>()!!.string
                instruction.opcode == Opcode.NEW_INSTANCE -> {
                    values[one!!.registerA] = if (instruction.getReference<TypeReference>()?.type == "Ljava/lang/StringBuilder;") TextBuilder().also(builders::add) else null
                }
                opcode.startsWith("iget") -> values[two!!.registerA] = instruction.getReference<FieldReference>()
                opcode.startsWith("move-result") -> values[one!!.registerA] = result
                opcode.startsWith("move") && two != null -> values[two.registerA] = values[two.registerB]
                opcode.startsWith("const") && one != null -> values[one.registerA] = null
                opcode.startsWith("invoke") -> {
                    val reference = instruction.getReference<MethodReference>() ?: throw PatchException("Model formatter invocation has no target")
                    val operands = instruction.registersUsed
                    val args = operands.map { values[it] }
                    if (reference.definingClass == "Ljava/lang/StringBuilder;") {
                        val builder = args.getOrNull(0) as? TextBuilder ?: throw PatchException("Model formatter builder lost provenance")
                        when (reference.name) {
                            "<init>" -> { if (reference.parameterTypes == listOf("Ljava/lang/String;")) builder.tokens.add(args[1]); result = null }
                            "append" -> {
                                val type = requireExactlyOne("StringBuilder append value parameter $reference", reference.parameterTypes).toString()
                                val wide = type == "J" || type == "D"
                                // DEX invokes count register words: append(long/double) carries
                                // receiver, low word and high word, but appends one labelled value.
                                if (reference.returnType != "Ljava/lang/StringBuilder;" ||
                                    args.size != (if (wide) 3 else 2) ||
                                    (wide && (operands[2] != operands[1] + 1 ||
                                        (args[1] is FieldReference && (args[1] as FieldReference).type != type))))
                                    throw PatchException("Unsupported formatter append: $reference")
                                builder.tokens.add(args[1]); result = builder
                            }
                            "toString" -> result = builder
                            else -> throw PatchException("Unsupported formatter operation: $reference")
                        }
                    } else if (args.any { it is TextBuilder } || reference.returnType == "Ljava/lang/StringBuilder;" ||
                        (reference.returnType == "Ljava/lang/String;" && args.any { it is FieldReference } && args.any { it is String && (it.startsWith(", ") || it.endsWith("=")) })) {
                        result = evaluate(helperLookup(reference), args, depth + 1)
                    } else if (reference.definingClass in listOf("Ljava/lang/Object;", "Ljava/lang/String;") && reference.name in listOf("toString", "valueOf")) {
                        result = args.getOrNull(0)
                    } else result = null
                }
                instruction.opcode == Opcode.RETURN_OBJECT -> return values[one!!.registerA]
                instruction.opcode == Opcode.RETURN_VOID -> return null
                instruction.opcode == Opcode.CHECK_CAST || instruction.opcode == Opcode.NOP -> Unit
                else -> throw PatchException("Unsupported formatter instruction ${instruction.opcode}: $target")
            }
        }
        return null
    }
    evaluate(method, if (AccessFlags.STATIC.isSet(method.accessFlags)) emptyList() else listOf(method.definingClass), 0)
    val matches = builders.flatMap { builder -> builder.tokens.zipWithNext().mapNotNull { (token, next) ->
        (next as? FieldReference)?.takeIf { token == label && it.definingClass == method.definingClass }
    } }.distinctBy(FieldReference::toString)
    return requireExactlyOne("Translation model value after '$label' in $method", matches)
}

/** R8 may outline several labels, leaving the final labelled value in the caller. */
internal fun tailLabelField(method: Method, label: String, helperLookup: (MethodReference) -> Method): FieldReference {
    val code = method.implementation?.instructions?.toList() ?: throw PatchException("Model has no toString body")
    val labelIndex = requireExactlyOne("Translation tail label '$label'", code.mapIndexedNotNull { index, instruction ->
        index.takeIf { instruction.getReference<StringReference>()?.string == label }
    })
    val register = (code[labelIndex] as OneRegisterInstruction).registerA
    var end = code.size
    for (index in labelIndex + 1 until code.size) if (code[index].destinationRegisterOrNull() == register) { end = index; break }
    val callIndex = requireExactlyOne("Outlined label helper call '$label'", (labelIndex + 1 until end).filter { index ->
        code[index].opcode in listOf(Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE) && register in code[index].registersUsed &&
            code[index].getReference<MethodReference>()?.let { it.returnType == "V" && "Ljava/lang/StringBuilder;" in it.parameterTypes } == true
    })
    val reference = code[callIndex].getReference<MethodReference>() ?: throw PatchException("Outlined label call has no reference")
    val helper = helperLookup(reference)
    val body = helper.implementation?.instructions?.toList() ?: throw PatchException("Outlined label helper has no body")
    if (body.size < 2 || body.any { it is OffsetInstruction } || body[body.lastIndex].opcode != Opcode.RETURN_VOID) throw PatchException("Outlined label helper has unproven control flow")
    val parameters = reference.parameterTypes.map(CharSequence::toString)
    if (parameters.any { it == "J" || it == "D" }) throw PatchException("Outlined label helper has an unverified wide-argument contract")
    val labelArgument = requireExactlyOne("Outlined label argument", code[callIndex].registersUsed.mapIndexedNotNull { index, value -> index.takeIf { value == register } })
    val builderArgument = requireExactlyOne("Outlined label builder", parameters.mapIndexedNotNull { index, value -> index.takeIf { value == "Ljava/lang/StringBuilder;" } })
    val last = body[body.lastIndex - 1]
    if (last.getReference<MethodReference>()?.toString() != "Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;" ||
        last.registersUsed != listOf(helper.p0Register + builderArgument, helper.p0Register + labelArgument)) throw PatchException("Outlined helper does not finish with the required label")
    // The proven helper appends the label last; the following field and append are its value.
    if (callIndex + 2 >= code.size) throw PatchException("Outlined label has no following model value")
    val read = code[callIndex + 1]
    val append = code[callIndex + 2]
    val field = read.getReference<FieldReference>() ?: throw PatchException("Outlined label is not followed by a model field")
    val registers = read as? TwoRegisterInstruction ?: throw PatchException("Model field has unexpected registers")
    if (read.opcode != Opcode.IGET_OBJECT || field.definingClass != method.definingClass || field.type != "Ljava/lang/String;" ||
        append.getReference<MethodReference>()?.toString() != "Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;" ||
        append.registersUsed != listOf(code[callIndex].registersUsed[builderArgument], registers.registerA)) throw PatchException("Outlined label value contract changed")
    return field
}
