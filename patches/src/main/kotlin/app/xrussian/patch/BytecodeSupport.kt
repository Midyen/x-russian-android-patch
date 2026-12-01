package app.xrussian.patch

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod

internal fun <T> requireExactlyOne(label: String, candidates: Collection<T>): T {
    if (candidates.size == 1) return candidates.single()
    val examples = candidates.take(8).joinToString()
    throw PatchException("Expected one $label, found ${candidates.size}${if (examples.isEmpty()) "" else ": $examples"}")
}

context(context: BytecodePatchContext)
internal fun Fingerprint.requireSingle(label: String): Match = requireExactlyOne(label, matchAllOrNull().orEmpty())

context(context: BytecodePatchContext)
internal fun <T> classDefFlatMap(transform: (ClassDef) -> List<T>): List<T> = buildList {
    context.classDefForEach { addAll(transform(it)) }
}

internal fun ClassDef.requirePublicFields(expected: List<FieldReference>) {
    for (field in expected) {
        val actual = requireExactlyOne("definition of $field", fields.filter { it.toString() == field.toString() })
        if (!AccessFlags.PUBLIC.isSet(actual.accessFlags) || AccessFlags.STATIC.isSet(actual.accessFlags)) {
            throw PatchException("Field $field is not a public instance property")
        }
    }
}

internal fun Instruction.destinationRegisterOrNull(): Int? =
    if (opcode.setsRegister() || opcode == Opcode.CHECK_CAST) (this as? OneRegisterInstruction)?.registerA else null

private val integerMoves = setOf(Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16)
private val integerLiterals = setOf(Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16)

/** Use only at a caller which already checked that the inspected range is straight-line. */
internal fun List<Instruction>.resolveIntegerLiteralOnCurrentPath(before: Int, register: Int): Int? {
    var current = register
    for (index in before - 1 downTo 0) {
        val instruction = this[index]
        val destination = instruction.destinationRegisterOrNull() ?: continue
        if (destination != current) {
            if (instruction.opcode.setsWideRegister() && destination + 1 == current) return null
            continue
        }
        if (instruction.opcode in integerLiterals) return (instruction as NarrowLiteralInstruction).narrowLiteral
        if (instruction.opcode !in integerMoves) return null
        current = (instruction as TwoRegisterInstruction).registerB
    }
    return null
}

internal fun Method.cloneMutable(name: String): MutableMethod = copy(name, implementation)

internal fun Method.withEmptyBody(extraRegisters: Int): MutableMethod {
    val body = implementation ?: throw PatchException("Cannot replace bodyless method $this")
    if (body.tryBlocks.isNotEmpty()) throw PatchException("Cannot replace the body with try handlers in $this")
    return copy(name, MutableMethodImplementation(body.registerCount + extraRegisters))
}

private fun Method.copy(name: String, body: com.android.tools.smali.dexlib2.iface.MethodImplementation?) =
    MutableMethod(ImmutableMethod(definingClass, name, parameters, returnType, accessFlags,
        annotations, hiddenApiRestrictions, body))

/**
 * Resolve and assemble against detached methods. A failed fingerprint leaves all host methods
 * untouched even when a patcher is asked to continue after an unsupported patch.
 */
internal class TranslationEdits(private val context: BytecodePatchContext) {
    private val replacements = linkedMapOf<String, MutableMethod>()
    private val additions = linkedMapOf<String, MutableMethod>()
    private val interfaces = linkedMapOf<String, String>()

    fun edit(reference: MethodReference): MutableMethod = replacements.getOrPut(reference.toString()) {
        val method = requireExactlyOne("method $reference", context.classDefBy(reference.definingClass).methods
            .filter { it.toString() == reference.toString() })
        method.cloneMutable(method.name)
    }

    fun replace(original: MethodReference, replacement: MutableMethod) {
        check(original.definingClass == replacement.definingClass)
        replacements[original.toString()] = replacement
    }

    fun add(method: MutableMethod) {
        if (additions.putIfAbsent(method.toString(), method) != null) throw PatchException("Duplicate generated method: $method")
    }

    fun implement(owner: String, contract: String) {
        if (contract in context.classDefBy(owner).interfaces || interfaces.putIfAbsent(owner, contract) != null) {
            throw PatchException("Extension interface $contract already attached to $owner")
        }
    }

    fun commit() {
        val removals = replacements.map { (reference, replacement) ->
            val owner = context.mutableClassDefBy(replacement.definingClass)
            owner to requireExactlyOne("original method for $reference", owner.methods.filter { it.toString() == reference })
        }
        val removed = removals.mapTo(hashSetOf()) { it.second.toString() }
        val installs = (replacements.values + additions.values).map { method ->
            val owner = context.mutableClassDefBy(method.definingClass)
            if (owner.methods.any { it.toString() == method.toString() && it.toString() !in removed }) {
                throw PatchException("Generated method already exists: $method")
            }
            // Materialize the emitted labels / instruction encodings before touching native methods.
            method.implementation?.instructions?.size
            owner to method
        }
        if (installs.map { it.second.toString() }.distinct().size != installs.size) throw PatchException("Conflicting translation edits")
        val interfaceEdits = interfaces.map { (owner, contract) -> context.mutableClassDefBy(owner) to contract }
        removals.forEach { (owner, method) -> owner.methods.remove(method) }
        installs.forEach { (owner, method) -> owner.methods.add(method) }
        interfaceEdits.forEach { (owner, contract) -> owner.interfaces.add(contract) }
    }
}
