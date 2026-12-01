package app.xrussian.dex

import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.BuilderOffsetInstruction
import com.android.tools.smali.dexlib2.builder.MethodImplementationBuilder
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class HookRelocationTest {
    @Test
    fun `existing goto to a return runs the injected hook first`() {
        val original = MethodImplementationBuilder(1).apply {
            addInstruction(BuilderInstruction10t(Opcode.GOTO, getLabel("finish")))
            addInstruction(BuilderInstruction10x(Opcode.NOP))
            addLabel("finish")
            addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
        }
        val method = MutableMethod(ImmutableMethod(
            "Lapp/xrussian/example/Fixture;", "test", emptyList(), "V",
            AccessFlags.STATIC.value, emptySet(), emptySet(), original.methodImplementation,
        ))

        val hook = method.insertHook(index = 2, relocateBranchTargets = true) { constInt(0, 1) }
        val instructions = checkNotNull(method.implementation).instructions
        val branch = assertIs<BuilderOffsetInstruction>(instructions.first())
        assertSame(instructions[hook.firstIndex].location, branch.target.location)
        assertEquals(Opcode.CONST_4, instructions[hook.firstIndex].opcode)
        assertEquals(Opcode.RETURN_VOID, instructions[hook.lastIndex + 1].opcode)
    }
}
