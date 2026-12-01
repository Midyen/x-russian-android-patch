import com.android.tools.smali.dexlib2.*;
import com.android.tools.smali.dexlib2.iface.*;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import com.android.tools.smali.dexlib2.iface.reference.*;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import java.io.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Inspects the emitted APK without loading or running any of its application code. */
public final class PatchedApkAudit {
    private static final String RUNTIME = "Lapp/xrussian/translator/";
    private static final String HOOKS = RUNTIME + "TranslationHooks;";
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final String SETTINGS = "app.xrussian.translator.LauncherActivity";
    private static final String AUTH_SERVICE = "app.xrussian.translator.AuthKeepAlive";
    private static int checks;
    private static void check(boolean value, String name) { if (!value) throw new AssertionError(name); checks++; }
    private static Map<String, ClassDef> read(String path) throws Exception {
        Map<String, ClassDef> result = new HashMap<>();
        MultiDexContainer<? extends DexFile> files = DexFileFactory.loadDexContainer(new File(path), Opcodes.getDefault());
        for (String name : files.getDexEntryNames()) for (ClassDef type : files.getEntry(name).getDexFile().getClasses()) {
            if (result.put(type.getType(), type) != null) throw new AssertionError("Duplicate class " + type.getType());
        }
        return result;
    }
    private static List<Method> methods(ClassDef owner) { List<Method> result = new ArrayList<>(); owner.getMethods().forEach(result::add); return result; }
    private static <T> T one(List<T> list, String description) { check(list.size() == 1, description + ": cardinality " + list.size()); return list.get(0); }
    private static List<Instruction> code(Method method) { List<Instruction> result = new ArrayList<>(); method.getImplementation().getInstructions().forEach(result::add); return result; }
    private static List<String> signature(MethodReference method) { List<String> result = new ArrayList<>(); method.getParameterTypes().forEach(type -> result.add(type.toString())); return result; }
    private static boolean calls(Instruction instruction, String name) {
        if (!(instruction instanceof ReferenceInstruction)) return false;
        Reference ref = ((ReferenceInstruction)instruction).getReference();
        return ref instanceof MethodReference && ((MethodReference)ref).getDefiningClass().equals(HOOKS) && ((MethodReference)ref).getName().equals(name);
    }
    private static List<Integer> operands(Instruction instruction) {
        List<Integer> result = new ArrayList<>();
        if (instruction instanceof FiveRegisterInstruction) {
            FiveRegisterInstruction r = (FiveRegisterInstruction)instruction;
            int[] args = {r.getRegisterC(),r.getRegisterD(),r.getRegisterE(),r.getRegisterF(),r.getRegisterG()};
            for (int i = 0; i < r.getRegisterCount(); i++) result.add(args[i]);
        } else {
            RegisterRangeInstruction r = (RegisterRangeInstruction)instruction;
            for (int i = 0; i < r.getRegisterCount(); i++) result.add(r.getStartRegister() + i);
        }
        return result;
    }
    private static Instruction latestWrite(List<Instruction> code, int before, int register) {
        for (int i = before - 1; i >= 0; i--) {
            Instruction instruction = code.get(i);
            if (instruction instanceof OneRegisterInstruction && ((OneRegisterInstruction)instruction).getRegisterA() == register
                    && !instruction.getOpcode().name.startsWith("invoke") && instruction.getOpcode() != Opcode.RETURN_OBJECT)
                return instruction;
        }
        throw new AssertionError("No preceding value for v" + register);
    }
    private static String stringValue(List<Instruction> instructions, int before, int register) {
        for (int depth = 0; depth < 16; depth++) {
            Instruction write = latestWrite(instructions, before, register);
            if ((write.getOpcode() == Opcode.CONST_STRING || write.getOpcode() == Opcode.CONST_STRING_JUMBO)
                    && write instanceof ReferenceInstruction && ((ReferenceInstruction)write).getReference() instanceof StringReference)
                return ((StringReference)((ReferenceInstruction)write).getReference()).getString();
            if (write instanceof TwoRegisterInstruction && write.getOpcode().name.startsWith("move-object")) {
                register = ((TwoRegisterInstruction)write).getRegisterB(); before = instructions.indexOf(write); continue;
            }
            return null;
        }
        throw new AssertionError("Cyclic or oversized source chain in the emitted ChatGPT payload");
    }
    private static void validateChatGptWireProfile(Map<String, ClassDef> classes) {
        ClassDef provider = classes.get("Lapp/xrussian/translator/ChatGptProvider;");
        check(provider != null, "Actual APK includes the authenticated ChatGPT provider");
        Method translate = one(methods(provider).stream().filter(method -> method.getImplementation() != null
                && signature(method).equals(Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;",
                    "Lapp/xrussian/translator/TranslationEngine$Cancellation;", "Z"))
                && method.getReturnType().equals("Lapp/xrussian/translator/TranslationEngine$Result;"))
                .collect(java.util.stream.Collectors.toList()), "Authenticated translate method in the emitted APK");
        List<Instruction> instructions = code(translate);
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("model", "gpt-6-luna"); expected.put("effort", "low"); expected.put("service_tier", "priority");
        Map<String, Integer> observed = new HashMap<>();
        int tierPut = -1;
        for (int index = 0; index < instructions.size(); index++) {
            Instruction instruction = instructions.get(index);
            if (!(instruction instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction)instruction).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference method = (MethodReference)ref;
            if (!method.getDefiningClass().equals("Lorg/json/JSONObject;") || !method.getName().equals("put")
                    || !signature(method).equals(Arrays.asList("Ljava/lang/String;", "Ljava/lang/Object;"))) continue;
            List<Integer> registers = operands(instruction);
            String key = stringValue(instructions, index, registers.get(1));
            if ("service_tier".equals(key)) tierPut = index;
            if (!expected.containsKey(key)) continue;
            observed.merge(key, 1, Integer::sum);
            check(expected.get(key).equals(stringValue(instructions, index, registers.get(2))),
                    "Actual emitted JSONObject payload binds " + key + " to the exact requested " + expected.get(key));
        }
        for (String key : expected.keySet()) check(Integer.valueOf(1).equals(observed.get(key)),
                "The emitted request sets " + key + " exactly once instead of merely containing a response-parser literal");
        check(tierPut >= 0, "Speed tier exists in the actual emitted request payload");
        int tierAddress = 0; for (int index = 0; index < tierPut; index++) tierAddress += instructions.get(index).getCodeUnits();
        boolean ordinaryBypass = false; int address = 0;
        for (int index = 0; index < tierPut; index++) {
            Instruction instruction = instructions.get(index);
            if (instruction.getOpcode() == Opcode.IF_EQZ && instruction instanceof OffsetInstruction
                && address + ((OffsetInstruction)instruction).getCodeOffset() > tierAddress) ordinaryBypass = true;
            address += instruction.getCodeUnits();
        }
        check(ordinaryBypass, "A real conditional branch bypasses service_tier for the ordinary profile");
        ClassDef engine = classes.get("Lapp/xrussian/translator/TranslationEngine;");
        Method execute = one(methods(engine).stream().filter(method -> method.getName().equals("execute") && method.getImplementation() != null)
            .collect(java.util.stream.Collectors.toList()), "Bounded job execution present in the actual APK");
        List<Instruction> execution = code(execute);
        check(execution.stream().anyMatch(instruction -> instruction instanceof NarrowLiteralInstruction && ((NarrowLiteralInstruction)instruction).getNarrowLiteral() == 6)
            && execution.stream().anyMatch(instruction -> instruction instanceof ReferenceInstruction && ((ReferenceInstruction)instruction).getReference() instanceof FieldReference
                && ((FieldReference)((ReferenceInstruction)instruction).getReference()).getName().equals("attempts")),
            "Actual job execution reads its retained attempt counter and enforces the six-attempt bound");
        for (String recovery : Arrays.asList("scheduleRecoveryLocked", "resumeRecoveredLocked"))
            check(execution.stream().anyMatch(instruction -> instruction instanceof ReferenceInstruction
                && ((ReferenceInstruction)instruction).getReference() instanceof MethodReference
                && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getDefiningClass().equals(engine.getType())
                && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getName().equals(recovery)),
                "Actual translation execution reaches automatic connection recovery: " + recovery);
        ClassDef settings = classes.get("Lapp/xrussian/translator/TranslationSettingsScreen$Screen;");
        check(settings != null, "Actual APK contains the translator settings screen");
        Method status = one(methods(settings).stream().filter(method -> method.getName().equals("authStatus") && method.getImplementation() != null)
            .collect(java.util.stream.Collectors.toList()), "Selected-profile account status request");
        List<Instruction> statusCode = code(status);
        check(statusCode.stream().anyMatch(instruction -> instruction instanceof ReferenceInstruction
            && ((ReferenceInstruction)instruction).getReference() instanceof MethodReference
            && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getDefiningClass().equals(provider.getType())
            && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getName().equals("localStatus")
            && signature((MethodReference)((ReferenceInstruction)instruction).getReference()).equals(Arrays.asList(
                "Lapp/xrussian/translator/ChatGptProvider$Callback;", "Z")))
            && statusCode.stream().anyMatch(instruction -> instruction instanceof ReferenceInstruction
                && ((ReferenceInstruction)instruction).getReference() instanceof FieldReference
                && ((FieldReference)((ReferenceInstruction)instruction).getReference()).getName().equals("CHATGPT_SPEED")),
            "Settings query actual selected Speed status instead of the standard-profile overload");
        Method google = one(methods(engine).stream().filter(method -> method.getName().equals("googlePart") && method.getImplementation() != null)
            .collect(java.util.stream.Collectors.toList()), "Actual Google transport method");
        int connected = -1, released = -1, headers = -1; List<Instruction> googleCode = code(google);
        for (int index = 0; index < googleCode.size(); index++) if (googleCode.get(index) instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)googleCode.get(index)).getReference();
            if (!(reference instanceof MethodReference)) continue; String name = ((MethodReference)reference).getName();
            if (name.equals("connect")) connected = index;
            if (name.equals("requestStarted") && released < 0) released = index;
            if (name.equals("getResponseCode")) headers = index;
        }
        check(connected >= 0 && released > connected && headers > released,
            "Actual Google request initiation releases the order gate before waiting for response headers");
    }
    private static void validateDividerSpacing(Method wrapper, Map<String, ClassDef> classes) {
        String modifier = "Landroidx/compose/ui/Modifier;";
        List<Instruction> instructions = code(wrapper); int padding = -1;
        for (int i = 0; i < instructions.size(); i++) if (instructions.get(i) instanceof ReferenceInstruction) {
            Reference ref = ((ReferenceInstruction)instructions.get(i)).getReference();
            if (ref instanceof MethodReference && ((MethodReference)ref).getReturnType().equals(modifier)
                    && signature((MethodReference)ref).equals(Arrays.asList(modifier,"F","F"))) {
                check(padding == -1, "Exactly one native divider padding call"); padding = i;
            }
        }
        check(padding >= 0, "Divider owns padding across timeline, replies and detail");
        List<Integer> arguments = operands(instructions.get(padding));
        Instruction horizontal = latestWrite(instructions, padding, arguments.get(1));
        Instruction vertical = latestWrite(instructions, padding, arguments.get(2));
        check(horizontal instanceof WideLiteralInstruction && ((WideLiteralInstruction)horizontal).getWideLiteral() == 0,
                "Divider has no extra horizontal inset");
        check(vertical instanceof WideLiteralInstruction && ((WideLiteralInstruction)vertical).getWideLiteral() == Float.floatToRawIntBits(8f),
                "Divider has 8dp top and bottom padding");
        Instruction result = instructions.get(padding + 1);
        check(result.getOpcode() == Opcode.MOVE_RESULT_OBJECT, "Padding result stays paired with its call");
        int padded = ((OneRegisterInstruction)result).getRegisterA(); int divider = -1;
        for (int i = padding + 2; i < instructions.size(); i++) if (instructions.get(i) instanceof ReferenceInstruction) {
            Reference ref = ((ReferenceInstruction)instructions.get(i)).getReference();
            if (ref instanceof MethodReference && ((MethodReference)ref).getDefiningClass().startsWith("Landroidx/compose/material3/")
                    && signature((MethodReference)ref).contains(modifier)) { divider = i; break; }
        }
        check(divider >= 0, "Padded modifier reaches native Divider");
        MethodReference reference = (MethodReference)((ReferenceInstruction)instructions.get(divider)).getReference();
        List<Integer> words = operands(instructions.get(divider));
        Method nativeDivider = one(methods(classes.get(reference.getDefiningClass())).stream().filter(it -> it.toString().equals(reference.toString())).collect(java.util.stream.Collectors.toList()), "Resolved padded Divider");
        int parameterWords = signature(reference).stream().mapToInt(it -> it.equals("J") || it.equals("D") ? 2 : 1).sum();
        int nativeSlot = nativeDivider.getImplementation().getRegisterCount() - parameterWords, word = 0;
        for (String type : signature(reference)) {
            if (type.equals(modifier)) {
                Instruction write = latestWrite(instructions, divider, words.get(word));
                check(write instanceof TwoRegisterInstruction && ((TwoRegisterInstruction)write).getRegisterB() == padded,
                        "Divider uses padded modifier instead of a default empty modifier");
            }
            final int candidate = nativeSlot;
            if (type.equals("I") && code(nativeDivider).stream().anyMatch(it -> it.getOpcode() == Opcode.AND_INT_LIT8
                    && ((TwoRegisterInstruction)it).getRegisterB() == candidate && ((WideLiteralInstruction)it).getWideLiteral() == 2)) {
                Instruction write = latestWrite(instructions, divider, words.get(word));
                check(write instanceof WideLiteralInstruction && ((WideLiteralInstruction)write).getWideLiteral() == 6,
                        "Kotlin defaults preserve padding while keeping native theme and thickness");
            }
            int width = type.equals("J") || type.equals("D") ? 2 : 1; nativeSlot += width; word += width;
        }
    }
    private static void validate(Method method, Map<String, ClassDef> classes) {
        MethodImplementation body = method.getImplementation(); int registers = body.getRegisterCount(), address = 0;
        Set<Integer> locations = new HashSet<>(); List<Integer> targets = new ArrayList<>();
        for (Instruction instruction : body.getInstructions()) {
            locations.add(address);
            if (instruction instanceof OffsetInstruction) targets.add(address + ((OffsetInstruction)instruction).getCodeOffset());
            if (instruction.getOpcode().name.startsWith("invoke") && instruction instanceof ReferenceInstruction) {
                MethodReference ref = (MethodReference)((ReferenceInstruction)instruction).getReference();
                int expected = instruction.getOpcode().name.startsWith("invoke-static") ? 0 : 1;
                for (String type : signature(ref)) expected += type.equals("J") || type.equals("D") ? 2 : 1;
                if (instruction instanceof FiveRegisterInstruction) {
                    FiveRegisterInstruction r = (FiveRegisterInstruction)instruction;
                    check(r.getRegisterCount() == expected && expected <= 5, "Invoke word count " + method + " -> " + ref);
                    int[] args = {r.getRegisterC(),r.getRegisterD(),r.getRegisterE(),r.getRegisterF(),r.getRegisterG()};
                    for (int i = 0; i < expected; i++) check(args[i] < registers && args[i] < 16, "Invoke register bounds " + method);
                } else {
                    RegisterRangeInstruction r = (RegisterRangeInstruction)instruction;
                    check(r.getRegisterCount() == expected && r.getStartRegister() + expected <= registers, "Range invoke bounds " + method + " -> " + ref);
                }
                if (classes.containsKey(ref.getDefiningClass())) {
                    check(ref.getDefiningClass().equals(method.getDefiningClass()) || AccessFlags.PUBLIC.isSet(classes.get(ref.getDefiningClass()).getAccessFlags()), "Foreign class must be public " + ref.getDefiningClass());
                    List<Method> resolved = new ArrayList<>();
                    for (Method candidate : classes.get(ref.getDefiningClass()).getMethods()) if (candidate.getName().equals(ref.getName()) && candidate.getReturnType().equals(ref.getReturnType()) && signature(candidate).equals(signature(ref))) resolved.add(candidate);
                    if (!resolved.isEmpty()) check(ref.getDefiningClass().equals(method.getDefiningClass()) || AccessFlags.PUBLIC.isSet(resolved.get(0).getAccessFlags()), "Foreign call must be public " + ref);
                }
            }
            address += instruction.getCodeUnits();
        }
        for (int target : targets) check(locations.contains(target), "Placed branch target " + method);
    }
    private static boolean hasString(ClassDef owner, String prefix) {
        if (owner == null) return false;
        for (Method method : owner.getMethods()) if (method.getImplementation() != null)
            for (Instruction instruction : code(method)) if (instruction instanceof ReferenceInstruction) {
                Reference reference = ((ReferenceInstruction)instruction).getReference();
                if (reference instanceof StringReference && ((StringReference)reference).getString().startsWith(prefix)) return true;
            }
        return false;
    }
    private static void validateOpenedPostPriority(Map<String, ClassDef> original, Map<String, ClassDef> patched) {
        List<Method> bridges = new ArrayList<>(), controllers = new ArrayList<>();
        for (Method method : patched.get(HOOKS).getMethods()) if (method.getName().equals("openedPostId")) bridges.add(method);
        Method bridge = one(bridges, "One installed opened-post identity bridge"); validate(bridge, patched);
        List<Instruction> identity = code(bridge); MethodReference getter = null; String route = null;
        for (Instruction instruction : identity) if (instruction instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)instruction).getReference();
            if (instruction.getOpcode() == Opcode.CHECK_CAST && reference instanceof TypeReference) route = ((TypeReference)reference).getType();
            if (reference instanceof MethodReference) {
                check(getter == null, "Opened identity bridge invokes one native accessor"); getter = (MethodReference)reference;
            }
        }
        check(route != null && getter != null && getter.getDefiningClass().equals(route) && getter.getParameterTypes().isEmpty()
                && getter.getReturnType().equals("J"), "Opened-post identity derives from the typed native route long accessor");
        final MethodReference identityGetter = getter;
        Method contract = one(methods(patched.get(route)).stream().filter(method -> method.getName().equals(identityGetter.getName())
                && signature(method).isEmpty() && method.getReturnType().equals("J")).collect(java.util.stream.Collectors.toList()), "Exact route identity capability");
        check(AccessFlags.PUBLIC.isSet(patched.get(route).getAccessFlags()) && AccessFlags.PUBLIC.isSet(contract.getAccessFlags())
                && AccessFlags.ABSTRACT.isSet(contract.getAccessFlags()) && !AccessFlags.STATIC.isSet(contract.getAccessFlags()),
                "Native route identity is a publicly accessible abstract instance capability");
        check(identity.stream().anyMatch(instruction -> instruction.getOpcode() == Opcode.MOVE_RESULT_WIDE)
                && identity.get(identity.size() - 1).getOpcode() == Opcode.RETURN_WIDE, "Opened-post identity preserves the full 64-bit post ID");
        for (ClassDef owner : patched.values()) for (Method method : owner.getMethods()) if (method.getImplementation() != null
                && code(method).stream().anyMatch(instruction -> calls(instruction, "onOpenedPost"))) controllers.add(method);
        Method controller = one(controllers, "One native detail-controller priority hook"); validate(controller, patched);
        List<Instruction> after = code(controller);
        check(controller.getName().equals("<init>"), "Opened-post priority is raised by the native detail controller constructor");
        int openIndex = -1, initializedAt = -1;
        int receiver = controller.getImplementation().getRegisterCount() - 1;
        for (String parameter : signature(controller)) receiver -= parameter.equals("J") || parameter.equals("D") ? 2 : 1;
        Set<Integer> receiverAliases = new HashSet<>(); receiverAliases.add(receiver);
        for (int index = 0; index < after.size(); index++) {
            Instruction instruction = after.get(index);
            if (calls(instruction, "onOpenedPost")) { check(openIndex < 0, "Exactly one opening hook in the native controller"); openIndex = index; }
            if (instruction.getOpcode().name.startsWith("invoke-direct") && instruction instanceof ReferenceInstruction) {
                Reference reference = ((ReferenceInstruction)instruction).getReference();
                if (reference instanceof MethodReference && ((MethodReference)reference).getName().equals("<init>")
                        && ((MethodReference)reference).getDefiningClass().equals(patched.get(controller.getDefiningClass()).getSuperclass())
                        && receiverAliases.contains(operands(instruction).get(0))) {
                    check(initializedAt < 0, "Exactly one native super constructor initializes the opened controller"); initializedAt = index;
                }
            }
            if (instruction.getOpcode().name.startsWith("move-object") && instruction instanceof TwoRegisterInstruction) {
                TwoRegisterInstruction move = (TwoRegisterInstruction)instruction;
                if (receiverAliases.contains(move.getRegisterB())) receiverAliases.add(move.getRegisterA());
                else receiverAliases.remove(move.getRegisterA());
            } else if (instruction.getOpcode().setsRegister() && instruction instanceof OneRegisterInstruction) {
                receiverAliases.remove(((OneRegisterInstruction)instruction).getRegisterA());
            }
        }
        check(initializedAt >= 0 && openIndex == initializedAt + 1 && after.get(openIndex).getOpcode().name.startsWith("invoke-static"),
                "Opening hook uses the actual initialized controller immediately after its native super constructor");
        int parameterRegister = receiver + 1, selectedRegister = -1;
        for (String parameter : signature(controller)) {
            if (parameter.equals(route)) { check(selectedRegister < 0, "Exactly one detail-route constructor parameter"); selectedRegister = parameterRegister; }
            parameterRegister += parameter.equals("J") || parameter.equals("D") ? 2 : 1;
        }
        check(selectedRegister >= 0 && operands(after.get(openIndex)).equals(Arrays.asList(receiver, selectedRegister))
                && selectedRegister != receiver, "Priority hook preserves controller identity and the exact native route parameter");
        Method beforeMethod = one(methods(original.get(controller.getDefiningClass())).stream().filter(method -> method.getName().equals(controller.getName())
                && signature(method).equals(signature(controller))).collect(java.util.stream.Collectors.toList()), "Exact unmodified detail controller");
        List<Instruction> before = code(beforeMethod);
        check(before.size() + 1 == after.size() && beforeMethod.getImplementation().getRegisterCount() == controller.getImplementation().getRegisterCount(), "Priority hook adds only one static invocation without changing native registers");
        int composerSlot = -1, nativeIdentityRead = -1;
        for (int index = 0; index < before.size(); index++) {
            int shifted = index < openIndex ? index : index + 1;
            check(before.get(index).getOpcode() == after.get(shifted).getOpcode(), "Native detail-controller opcode preserved");
            if (before.get(index) instanceof ReferenceInstruction) {
                Reference reference = ((ReferenceInstruction)before.get(index)).getReference();
                check(reference.toString().equals(((ReferenceInstruction)after.get(shifted)).getReference().toString()), "Native detail-controller reference preserved");
                if (reference instanceof StringReference && ((StringReference)reference).getString().equals("inline-composer-slot")) composerSlot = index;
                if (reference instanceof MethodReference && reference.toString().equals(getter.toString())) nativeIdentityRead = index;
            }
        }
        check(composerSlot >= openIndex && nativeIdentityRead > composerSlot, "Opened-controller reservation precedes the inline composer and consumption of the same route identity");
        Method opened = one(methods(patched.get(HOOKS)).stream().filter(method -> method.getName().equals("onOpenedPost"))
                .collect(java.util.stream.Collectors.toList()), "Actual runtime controller/route wrapper");
        check(signature(opened).equals(Arrays.asList("Ljava/lang/Object;", "Ljava/lang/Object;")), "Runtime opening wrapper receives controller identity separately from post identity");
        Method openedId = one(methods(patched.get(HOOKS)).stream().filter(method -> method.getName().equals("onOpenedPostId")
                && signature(method).equals(Arrays.asList("Ljava/lang/Object;", "J"))).collect(java.util.stream.Collectors.toList()), "Controller-aware runtime opened-ID handler");
        check(code(openedId).stream().anyMatch(instruction -> instruction instanceof ReferenceInstruction
                && ((ReferenceInstruction)instruction).getReference() instanceof MethodReference
                && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getName().equals("isConfiguredEnabled")),
                "Settings readiness cannot be mistaken for disabled translation when reserving an unknown opened post");
        Method drain = one(methods(patched.get(HOOKS)).stream().filter(method -> method.getName().equals("drainOrdered"))
                .collect(java.util.stream.Collectors.toList()), "Native ordered admission guard");
        int ensure = -1, enabled = -1, batch = -1;
        for (int index = 0; index < code(drain).size(); index++) {
            Instruction instruction = code(drain).get(index);
            if (!(instruction instanceof ReferenceInstruction) || !(((ReferenceInstruction)instruction).getReference() instanceof MethodReference)) continue;
            MethodReference reference = (MethodReference)((ReferenceInstruction)instruction).getReference();
            if (reference.getName().equals("ensureOpenedPreparation")) ensure = index;
            if (reference.getName().equals("isEnabled")) enabled = index;
            if (reference.getName().equals("translateBatch")) { batch = index; check(signature(reference).equals(Arrays.asList("Ljava/util/List;", "Ljava/util/List;")), "Native snapshot supplies both new sources and its current visible order"); }
        }
        check(ensure >= 0 && enabled > ensure && batch > enabled, "Provider revisions reestablish the opened-main reservation before ordinary native admission");
        List<Method> cleanupMethods = new ArrayList<>();
        for (ClassDef owner : patched.values()) for (Method method : owner.getMethods()) if (method.getImplementation() != null
                && !method.getDefiningClass().equals(HOOKS) && code(method).stream().anyMatch(instruction -> calls(instruction, "onClosedPost"))) cleanupMethods.add(method);
        Method cleanup = one(cleanupMethods, "One verified native detail-controller cleanup hook"); validate(cleanup, patched);
        List<String> expectedCleanupSignature = AccessFlags.STATIC.isSet(cleanup.getAccessFlags())
                ? Collections.singletonList(controller.getDefiningClass()) : Collections.emptyList();
        check(cleanup.getDefiningClass().equals(controller.getDefiningClass()) && cleanup.getReturnType().equals("V")
                && signature(cleanup).equals(expectedCleanupSignature),
                "Native cleanup retains the exact controller identity contract");
        List<Instruction> cleanupAfter = code(cleanup);
        int cleanupReceiver = cleanup.getImplementation().getRegisterCount() - 1;
        check(calls(cleanupAfter.get(0), "onClosedPost") && operands(cleanupAfter.get(0)).equals(Collections.singletonList(cleanupReceiver)),
                "Cleanup entry releases only its own initialized controller");
        Method cleanupBefore = one(methods(original.get(cleanup.getDefiningClass())).stream().filter(method -> method.getName().equals(cleanup.getName())
                && signature(method).equals(signature(cleanup)) && method.getReturnType().equals(cleanup.getReturnType()))
                .collect(java.util.stream.Collectors.toList()), "Original native cleanup method");
        List<Instruction> cleanupOriginal = code(cleanupBefore);
        check(cleanupAfter.size() == cleanupOriginal.size() + 1 && cleanupBefore.getImplementation().getRegisterCount() == cleanup.getImplementation().getRegisterCount(),
                "Cleanup hook adds one invocation while preserving the native register contract");
        for (int index = 0; index < cleanupOriginal.size(); index++) {
            check(cleanupOriginal.get(index).getOpcode() == cleanupAfter.get(index + 1).getOpcode(), "Original native cleanup opcode is preserved");
            if (cleanupOriginal.get(index) instanceof ReferenceInstruction) check(((ReferenceInstruction)cleanupOriginal.get(index)).getReference().toString()
                    .equals(((ReferenceInstruction)cleanupAfter.get(index + 1)).getReference().toString()), "Original native cleanup reference is preserved");
        }
        boolean destroyed = false, constructorCleanup = false; List<Method> destroyCallbacks = new ArrayList<>();
        for (Instruction instruction : before) if (instruction instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)instruction).getReference();
            if (reference instanceof FieldReference && ((FieldReference)reference).getName().equals("DESTROYED")) destroyed = true;
            if (reference instanceof MethodReference && reference.toString().equals(cleanupBefore.toString())) constructorCleanup = true;
        }
        for (ClassDef owner : original.values()) if (owner.getType().startsWith("Lcom/arkivanov/"))
            for (Method method : methods(owner)) if (method.getName().equals("onDestroy") && signature(method).isEmpty()
                    && method.getReturnType().equals("V") && !AccessFlags.STATIC.isSet(method.getAccessFlags())
                    && AccessFlags.PUBLIC.isSet(method.getAccessFlags()) && method.getImplementation() != null && code(method).stream().anyMatch(instruction ->
                        instruction instanceof ReferenceInstruction && ((ReferenceInstruction)instruction).getReference().toString().equals(cleanupBefore.toString()))) destroyCallbacks.add(method);
        check(destroyed && constructorCleanup && destroyCallbacks.size() == 1, "The same native cleanup is used by the constructor's DESTROYED gate and public lifecycle onDestroy callback");
        Method destroyCallback = destroyCallbacks.get(0);
        List<String> listenerContracts = new ArrayList<>();
        for (String type : original.get(destroyCallback.getDefiningClass()).getInterfaces())
            if (methods(original.get(type)).stream().anyMatch(method -> method.getName().equals("onDestroy")
                    && signature(method).isEmpty() && method.getReturnType().equals("V"))) listenerContracts.add(type);
        check(listenerContracts.size() == 1, "Native destruction callback implements one exact lifecycle listener contract");
        String listener = listenerContracts.get(0);
        check(before.stream().anyMatch(instruction -> instruction.getOpcode().name.startsWith("invoke-interface")
                && instruction instanceof ReferenceInstruction && ((ReferenceInstruction)instruction).getReference() instanceof MethodReference
                && signature((MethodReference)((ReferenceInstruction)instruction).getReference()).equals(Collections.singletonList(listener))
                && ((MethodReference)((ReferenceInstruction)instruction).getReference()).getReturnType().equals("V")),
                "Native controller registers the exact cleanup listener with its own lifecycle");
    }
    private static Method installedBridge(Map<String, ClassDef> classes, String name, String result) {
        Method bridge = one(methods(classes.get(HOOKS)).stream().filter(method -> method.getName().equals(name))
                .collect(java.util.stream.Collectors.toList()), "One installed timeline bridge " + name);
        check(signature(bridge).equals(Collections.singletonList("Ljava/lang/Object;")) && bridge.getReturnType().equals(result),
                "Typed native timeline bridge signature " + name);
        validate(bridge, classes); return bridge;
    }
    private static FieldReference projectedField(Method bridge, Map<String, ClassDef> original, Map<String, ClassDef> patched, String anchor) {
        List<FieldReference> fields = new ArrayList<>(); String checkedType = null;
        for (Instruction instruction : code(bridge)) if (instruction instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)instruction).getReference();
            if (instruction.getOpcode() == Opcode.CHECK_CAST && reference instanceof TypeReference) checkedType = ((TypeReference)reference).getType();
            if (reference instanceof FieldReference) { check(instruction.getOpcode() == Opcode.IGET_OBJECT, "Timeline bridge reads a native object field"); fields.add((FieldReference)reference); }
        }
        check(fields.size() == 1, "Exactly one native field is projected by " + bridge.getName());
        FieldReference field = fields.get(0);
        check(field.getDefiningClass().equals(checkedType) && hasString(original.get(checkedType), anchor),
                "Projection owner is the exact semantic native model " + anchor);
        List<Field> nativeFields = new ArrayList<>(), exportedFields = new ArrayList<>();
        original.get(checkedType).getFields().forEach(value -> { if (value.toString().equals(field.toString())) nativeFields.add(value); });
        patched.get(checkedType).getFields().forEach(value -> { if (value.toString().equals(field.toString())) exportedFields.add(value); });
        check(nativeFields.size() == 1 && exportedFields.size() == 1 && AccessFlags.PUBLIC.isSet(exportedFields.get(0).getAccessFlags()),
                "Projection field is an existing native field exported without a type change");
        check(AccessFlags.PUBLIC.isSet(patched.get(checkedType).getAccessFlags()), "Projected native model is publicly accessible");
        return field;
    }
    private static void validateTimelineOrder(Map<String, ClassDef> original, Map<String, ClassDef> patched) {
        Method items = installedBridge(patched, "timelineItems", "Ljava/util/List;"), unwrap = installedBridge(patched, "timelineItem", "Ljava/lang/Object;"),
                children = installedBridge(patched, "timelineChildren", "Ljava/util/List;"), result = installedBridge(patched, "timelinePostResult", "Ljava/lang/Object;"),
                identity = installedBridge(patched, "postResultId", "Ljava/lang/String;"), quote = installedBridge(patched, "quotedPostResult", "Ljava/lang/Object;");
        FieldReference list = projectedField(items, original, patched, "Success(timelineType="),
                nested = projectedField(unwrap, original, patched, "UrtTimelineModuleItem(item="),
                module = projectedField(children, original, patched, "UrtTimelineModule(innerContent="),
                post = projectedField(result, original, patched, "UrtTimelinePost(postResult="),
                quoted = projectedField(quote, original, patched, "ContextualPost(canonicalPost=");
        check(list.getType().equals("Ljava/util/List;") || patched.get(list.getType()).getInterfaces().contains("Ljava/util/List;"),
                "Ready snapshot exposes the actual ordered native List capability");
        check(module.getType().equals("Ljava/util/List;") && patched.get(module.getDefiningClass()).getInterfaces().contains(nested.getType())
                && patched.get(post.getDefiningClass()).getInterfaces().contains(nested.getType()), "Module children and wrapped posts use the same native row contract");
        check(quoted.getType().equals(post.getType()) && patched.get(quoted.getDefiningClass()).getInterfaces().contains(post.getType()),
                "Quoted post results preserve the exact native post-result identity contract");
        for (Method guarded : Arrays.asList(unwrap, children, result, quote)) {
            List<Instruction> instructions = code(guarded);
            check(instructions.stream().anyMatch(instruction -> instruction.getOpcode() == Opcode.INSTANCE_OF)
                    && instructions.stream().anyMatch(instruction -> instruction.getOpcode() == Opcode.IF_EQZ), "Native projection is guarded against unrelated row kinds: " + guarded.getName());
        }
        check(code(unwrap).get(code(unwrap).size() - 1).getOpcode() == Opcode.RETURN_OBJECT,
                "Non-module rows retain identity through the timeline unwrap bridge");
        List<MethodReference> idCalls = new ArrayList<>();
        for (Instruction instruction : code(identity)) if (instruction instanceof ReferenceInstruction && ((ReferenceInstruction)instruction).getReference() instanceof MethodReference)
            idCalls.add((MethodReference)((ReferenceInstruction)instruction).getReference());
        check(idCalls.size() == 2 && signature(idCalls.get(0)).isEmpty() && idCalls.get(0).getReturnType().startsWith("L")
                && idCalls.get(1).toString().equals("Ljava/lang/Object;->toString()Ljava/lang/String;"), "Post identity uses the native identifier accessor without truncation or guessed fields");
        Method idGetter = one(methods(patched.get(idCalls.get(0).getDefiningClass())).stream().filter(method -> method.toString().equals(idCalls.get(0).toString()))
                .collect(java.util.stream.Collectors.toList()), "Resolved native post-result identifier capability");
        check(AccessFlags.PUBLIC.isSet(patched.get(idGetter.getDefiningClass()).getAccessFlags())
                && AccessFlags.PUBLIC.isSet(idGetter.getAccessFlags()) && AccessFlags.ABSTRACT.isSet(idGetter.getAccessFlags())
                && !AccessFlags.STATIC.isSet(idGetter.getAccessFlags()), "Native post identity is a public abstract instance capability");
        List<Method> snapshots = new ArrayList<>();
        for (ClassDef owner : patched.values()) for (Method method : owner.getMethods()) if (method.getImplementation() != null
                && code(method).stream().anyMatch(instruction -> calls(instruction, "onTimelinePublished"))) snapshots.add(method);
        Method snapshot = one(snapshots, "One native ready-snapshot constructor is ordered"); validate(snapshot, patched);
        check(snapshot.getName().equals("<init>") && snapshot.getDefiningClass().equals(list.getDefiningClass()), "Timeline admission is bound to the actual ready snapshot constructor");
        ClassDef referenceOwner = original.get(snapshot.getDefiningClass());
        Method beforeMethod = one(methods(referenceOwner).stream().filter(method -> method.getName().equals(snapshot.getName())
                && signature(method).equals(signature(snapshot))).collect(java.util.stream.Collectors.toList()), "Original native ready-snapshot constructor");
        List<Instruction> before = code(beforeMethod), after = code(snapshot);
        int parameterWords = signature(snapshot).stream().mapToInt(type -> type.equals("J") || type.equals("D") ? 2 : 1).sum();
        int receiver = snapshot.getImplementation().getRegisterCount() - parameterWords - 1;
        int hooks = 0, fieldStores = 0;
        for (int index = 0; index < after.size(); index++) {
            Instruction instruction = after.get(index);
            if (calls(instruction, "onTimelinePublished")) {
                hooks++;
                check(index + 1 < after.size() && after.get(index + 1).getOpcode() == Opcode.RETURN_VOID
                        && operands(instruction).equals(Collections.singletonList(receiver)) && fieldStores > 0,
                        "Snapshot order is published after the row list is stored and before normal return");
            }
            if (instruction.getOpcode() == Opcode.IPUT_OBJECT && instruction instanceof ReferenceInstruction
                    && ((ReferenceInstruction)instruction).getReference().toString().equals(list.toString())) {
                check(((TwoRegisterInstruction)instruction).getRegisterB() == receiver, "The native row store targets the published receiver");
                fieldStores++;
            }
        }
        check(hooks == before.stream().filter(instruction -> instruction.getOpcode() == Opcode.RETURN_VOID).count()
                && hooks == after.stream().filter(instruction -> instruction.getOpcode() == Opcode.RETURN_VOID).count(),
                "Every ordinary native snapshot return publishes its final row order once");
        var afterWithoutTranslation = after.stream().filter(it -> !calls(it, "onTimelinePublished")).toList();
        check(before.size() == afterWithoutTranslation.size(), "Timeline retains the other source's code");
        for (int i = 0; i < before.size(); i++) {
            var expected = before.get(i);
            var actual = afterWithoutTranslation.get(i);
            check(expected.getOpcode() == actual.getOpcode(), "The timeline retains the existing instruction " + i);
            if (expected instanceof ReferenceInstruction ref) {
                check(actual instanceof ReferenceInstruction retained && ref.getReference().toString().equals(retained.getReference().toString()),
                        "The timeline retains the existing method or field reference " + i);
            }
        }
        Method collect = one(methods(patched.get(HOOKS)).stream().filter(method -> method.getName().equals("collectTimeline"))
                .collect(java.util.stream.Collectors.toList()), "One bounded row/module/quote collector");
        List<String> traversal = new ArrayList<>();
        for (Instruction instruction : code(collect)) for (String name : Arrays.asList("timelineItem", "timelineChildren", "timelinePostResult", "postResultId", "quotedPostResult"))
            if (calls(instruction, name)) traversal.add(name);
        check(traversal.equals(Arrays.asList("timelineItem", "timelineChildren", "timelinePostResult", "postResultId", "quotedPostResult")),
                "Ready rows unwrap modules before post identity and visit each main source before its quote");
    }
    private static void validateColumnLayout(Method wrapper, Map<String, ClassDef> classes) {
        List<Instruction> instructions = code(wrapper);
        String modifier = "Landroidx/compose/ui/Modifier;", composer = "Landroidx/compose/runtime/Composer;";
        List<Integer> renderers = new ArrayList<>(); int policy = -1, materialize = -1;
        FieldReference policyField = null;
        for (int i = 0; i < instructions.size(); i++) if (instructions.get(i) instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)instructions.get(i)).getReference();
            if (reference instanceof MethodReference) {
                MethodReference method = (MethodReference)reference;
                if (method.getName().equals("xrussianTranslationOriginalPostText")) renderers.add(i);
                if (method.getReturnType().equals(modifier) && signature(method).equals(Arrays.asList(composer, modifier))) {
                    check(materialize < 0, "Exactly one container modifier materialization"); materialize = i;
                }
            } else if (reference instanceof FieldReference && instructions.get(i).getOpcode() == Opcode.SGET_OBJECT &&
                    hasString(classes.get(((FieldReference)reference).getType()), "ColumnMeasurePolicy(verticalArrangement=")) {
                check(policy < 0, "Exactly one native vertical Column policy"); policy = i; policyField = (FieldReference)reference;
            }
        }
        check(renderers.size() == 3, "Pair and unchanged branches retain the same native renderer");
        check(policy >= 0 && materialize > policy && materialize < renderers.get(0),
            "Original and translation enter their own vertical container before rendering");
        List<String> types = signature(wrapper); int word = wrapper.getImplementation().getRegisterCount();
        for (String type : types) word -= type.equals("J") || type.equals("D") ? 2 : 1;
        int modifierParameter = -1;
        for (String type : types) { if (type.equals(modifier)) modifierParameter = word; word += type.equals("J") || type.equals("D") ? 2 : 1; }
        List<Integer> materializeWords = operands(instructions.get(materialize));
        Instruction materializeInput = latestWrite(instructions, materialize, materializeWords.get(1));
        check(materializeInput instanceof TwoRegisterInstruction, "Container receives saved incoming modifier");
        int savedModifier = ((TwoRegisterInstruction)materializeInput).getRegisterB();
        boolean savesIncoming = false;
        for (int i = 0; i < materialize; i++) if (instructions.get(i) instanceof TwoRegisterInstruction) {
            TwoRegisterInstruction move = (TwoRegisterInstruction)instructions.get(i);
            if (move.getRegisterA() == savedModifier && move.getRegisterB() == modifierParameter &&
                instructions.get(i).getOpcode().name.startsWith("move-object")) savesIncoming = true;
        }
        check(savesIncoming, "Parent weight/layout data is applied to the pair once");
        Instruction firstChildModifier = latestWrite(instructions, renderers.get(0), modifierParameter);
        check(firstChildModifier instanceof TwoRegisterInstruction, "Child modifier is explicitly assigned");
        int emptyRegister = ((TwoRegisterInstruction)firstChildModifier).getRegisterB();
        Instruction emptyValue = latestWrite(instructions, instructions.indexOf(firstChildModifier), emptyRegister);
        check(emptyValue.getOpcode() == Opcode.SGET_OBJECT && ((ReferenceInstruction)emptyValue).getReference() instanceof FieldReference,
            "Native empty Modifier is used for text children");
        FieldReference empty = (FieldReference)((ReferenceInstruction)emptyValue).getReference();
        check(classes.containsKey(empty.getType()) && classes.get(empty.getType()).getInterfaces().contains(modifier),
            "Child modifier retains actual native identity implementation");
        check(latestWrite(instructions, renderers.get(1), modifierParameter) == firstChildModifier,
            "Translation cannot repeat the parent weight, alignment or padding");
        int closeNode = -1, closeGroup = -1, startGroup = -1, updates = 0;
        String endReference = null;
        for (int i = 0; i < instructions.size(); i++) if (instructions.get(i) instanceof ReferenceInstruction) {
            Reference reference = ((ReferenceInstruction)instructions.get(i)).getReference();
            if (!(reference instanceof MethodReference)) continue;
            MethodReference method = (MethodReference)reference;
            if (method.getDefiningClass().startsWith("Landroidx/compose/runtime/") &&
                    method.getReturnType().equals("V") && signature(method).equals(Arrays.asList("I"))) {
                check(startGroup < 0, "Exactly one wrapper composition group"); startGroup = i;
            }
            if (method.getReturnType().equals("V") && signature(method).equals(Arrays.asList(composer, "Ljava/lang/Object;", "Lkotlin/jvm/functions/Function2;"))) {
                updates++;
                if (updates == 1) {
                    Instruction value = latestWrite(instructions, i, operands(instructions.get(i)).get(1));
                    check(value instanceof ReferenceInstruction && ((ReferenceInstruction)value).getReference().toString().equals(policyField.toString()),
                        "Owned node uses Column rather than inherited Row measure policy");
                }
            }
            if (method.getDefiningClass().startsWith("Landroidx/compose/runtime/") &&
                    method.getReturnType().equals("V") && signature(method).equals(Arrays.asList("Z"))) {
                Instruction value = latestWrite(instructions, i, operands(instructions.get(i)).get(1));
                check(value instanceof WideLiteralInstruction, "Compose end operation has explicit typed flag");
                long flag = ((WideLiteralInstruction)value).getWideLiteral();
                if (flag == 1) { check(closeNode < 0, "Exactly one owned node close"); closeNode = i; endReference = method.toString(); }
                else if (flag == 0) { check(closeGroup < 0, "Exactly one owned group close"); closeGroup = i; check(method.toString().equals(endReference), "Node and group use proven native end contract"); }
                else throw new AssertionError("Unexpected Compose end flag");
            }
        }
        check(updates == 4, "Column binds native policy, locals, composite key and modifier");
        check(startGroup >= 0 && startGroup < policy, "Owned group covers pending-to-completed replacement");
        check(closeNode > renderers.get(1) && closeNode < renderers.get(2) && closeGroup > renderers.get(2),
            "Pair closes its node; unchanged branch bypasses the node and closes the same group");
        boolean emptyTranslationClosesNode = false;
        int address = 0, nodeCloseAddress = 0;
        for (int i = 0; i < instructions.size(); i++) { if (i == closeNode - 3) nodeCloseAddress = address; address += instructions.get(i).getCodeUnits(); }
        address = 0;
        for (int i = 0; i < instructions.size(); i++) {
            Instruction instruction = instructions.get(i);
            if (i > renderers.get(0) && i < renderers.get(1) && instruction.getOpcode() == Opcode.IF_NEZ)
                emptyTranslationClosesNode |= address + ((OffsetInstruction)instruction).getCodeOffset() == nodeCloseAddress;
            address += instruction.getCodeUnits();
        }
        check(emptyTranslationClosesNode, "Original-only full plan cannot leave the owned node open");
    }
    private static void validateFullExpansion(Method wrapper, Map<String, ClassDef> original, Map<String, ClassDef> classes) {
        List<Instruction> instructions = code(wrapper);
        int word = wrapper.getImplementation().getRegisterCount() - signature(wrapper).stream().mapToInt(it -> it.equals("J") || it.equals("D") ? 2 : 1).sum();
        int callback = -1, suffix = -1, callbackIndex = -1, modifierIndex = signature(wrapper).indexOf("Landroidx/compose/ui/Modifier;");
        List<String> types = signature(wrapper);
        int limitIndex = modifierIndex + 1;
        while (limitIndex < types.size() && types.get(limitIndex).equals("Z")) limitIndex++;
        check(limitIndex > modifierIndex + 1 && limitIndex + 1 < types.size() && types.get(limitIndex).equals("I"),
            "Native expansion line limit follows the entity flags");
        int suffixIndex = limitIndex + 1;
        Set<Integer> entityFlags = new HashSet<>();
        for (int i = 0; i < types.size(); i++) {
            String type = types.get(i);
            if (type.equals("Lkotlin/jvm/functions/Function0;")) callback = word;
            if (type.equals("Lkotlin/jvm/functions/Function0;")) callbackIndex = i;
            if (i > modifierIndex && i < limitIndex) entityFlags.add(word);
            if (i == suffixIndex) suffix = word;
            word += type.equals("J") || type.equals("D") ? 2 : 1;
        }
        check(callback >= 0, "Expansion callback resolved from actual signature");
        int guard = -1, firstRender = -1;
        for (int i = 0; i < instructions.size(); i++) {
            if (instructions.get(i).getOpcode() == Opcode.IF_EQZ && guard < 0) guard = i;
            if (instructions.get(i) instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction)instructions.get(i)).getReference();
                if (ref instanceof MethodReference && ((MethodReference)ref).getName().equals("xrussianTranslationOriginalPostText")) { firstRender = i; break; }
            }
        }
        check(guard >= 0 && firstRender > guard, "Callback override is inside the full display-plan branch");
        Instruction clear = latestWrite(instructions, firstRender, callback);
        check(clear instanceof WideLiteralInstruction && ((WideLiteralInstruction)clear).getWideLiteral() == 0,
            "Full post does not intercept first detail tap with its native expansion action");
        Instruction suffixClear = latestWrite(instructions, firstRender, suffix);
        check(suffixClear instanceof WideLiteralInstruction && ((WideLiteralInstruction)suffixClear).getWideLiteral() == 0,
            "Full original and translation cannot append a copied Show more annotation");
        for (int i = guard + 1; i < firstRender; i++) if (instructions.get(i) instanceof OneRegisterInstruction)
            check(!entityFlags.contains(((OneRegisterInstruction)instructions.get(i)).getRegisterA()),
                "Original entity flags stay native");
        int expectedMask = (1 << limitIndex) | (1 << suffixIndex) | (1 << callbackIndex), maskCall = -1;
        for (int i = guard + 1; i < firstRender; i++) if (calls(instructions.get(i), "explicitExpansionDefaults")) maskCall = i;
        check(maskCall >= 0, "Explicit full-body controls survive Kotlin defaults");
        Instruction mask = latestWrite(instructions, maskCall, operands(instructions.get(maskCall)).get(1));
        check(mask instanceof WideLiteralInstruction && ((WideLiteralInstruction)mask).getWideLiteral() == expectedMask,
            "Only maxLines, trailing Show more and expansion callback defaults are cleared");
        int clearIndex = instructions.indexOf(clear), address = 0, target = -1;
        for (int i = 0; i < instructions.size(); i++) {
            if (i == guard) target = address + ((OffsetInstruction)instructions.get(i)).getCodeOffset();
            if (i == clearIndex) check(i > guard && address < target, "Pending or disabled display bypasses callback suppression");
            address += instructions.get(i).getCodeUnits();
        }
        List<Method> getters = new ArrayList<>();
        for (ClassDef owner : classes.values()) for (Method method : owner.getMethods()) if (method.getImplementation() != null && code(method).stream().anyMatch(it -> calls(it, "nativeExpandable"))) getters.add(method);
        Method getter = one(getters, "One shared native note expansion capability"); validate(getter, classes);
        List<Instruction> code = code(getter);
        check(code.get(0) instanceof TwoRegisterInstruction && code.get(1).getOpcode() == Opcode.IGET_BOOLEAN,
            "Expansion getter preserves its receiver before reading native boolean");
        check(operands(code.get(2)).equals(Arrays.asList(0,1)) && code.get(3).getOpcode() == Opcode.MOVE_RESULT && code.get(4).getOpcode() == Opcode.RETURN,
            "Expansion override returns the typed boolean with paired result");
        if (AccessFlags.STATIC.isSet(getter.getAccessFlags())) {
            check(signature(getter).equals(List.of(getter.getDefiningClass())), "Inline expansion bridge accepts the exact native note object");
            Reference field = ((ReferenceInstruction)code.get(1)).getReference();
            int convertedReads = 0;
            for (ClassDef owner : classes.values()) for (Method method : owner.getMethods()) {
                if (method.getImplementation() == null) continue;
                var after = code(method);
                if (after.stream().noneMatch(instruction -> references(instruction, getter))) continue;
                Method before = one(methods(original.get(method.getDefiningClass())).stream()
                    .filter(candidate -> candidate.toString().equals(method.toString())).toList(), "Original inline consumer");
                List<ExpansionRead> expected = new ArrayList<>();
                var previous = code(before);
                for (int i = 0; i < previous.size(); i++) {
                    var instruction = previous.get(i);
                    if (instruction.getOpcode() != Opcode.IGET_BOOLEAN || !references(instruction, field)) continue;
                    var read = (TwoRegisterInstruction) instruction;
                    expected.add(new ExpansionRead(read.getRegisterB(), read.getRegisterA(),
                        guardedNoteRead(previous, i, read.getRegisterB(), getter.getDefiningClass())));
                }
                List<ExpansionRead> actual = new ArrayList<>();
                for (int i = 0; i < after.size(); i++) {
                    var instruction = after.get(i);
                    if (instruction.getOpcode() == Opcode.IGET_BOOLEAN && references(instruction, field)) {
                        var read = (TwoRegisterInstruction) instruction;
                        actual.add(new ExpansionRead(read.getRegisterB(), read.getRegisterA(), false));
                    } else if (references(instruction, getter)) {
                        var arguments = operands(instruction);
                        check(instruction.getOpcode().name.startsWith("invoke-static") && arguments.size() == 1
                                && guardedNoteRead(after, i, arguments.get(0), getter.getDefiningClass())
                                && i + 1 < after.size() && after.get(i + 1).getOpcode() == Opcode.MOVE_RESULT,
                            "Inline expansion retains the null guard and paired Boolean result in " + method);
                        actual.add(new ExpansionRead(arguments.get(0), ((OneRegisterInstruction) after.get(i + 1)).getRegisterA(), true));
                        convertedReads++;
                    }
                }
                check(expected.equals(actual), "All expansion reads retain their original order and registers, and unguarded reads stay native: " + method);
            }
            check(convertedReads > 0, "The new typed expansion bridge has real native consumers");
        }
    }

    private record ExpansionRead(int receiver, int result, boolean converted) {}

    private static boolean references(Instruction instruction, Reference expected) {
        return instruction instanceof ReferenceInstruction reference && reference.getReference().toString().equals(expected.toString());
    }

    private static boolean guardedNoteRead(List<Instruction> code, int index, int receiver, String noteType) {
        if (index < 3) return false;
        var guard = code.get(index - 1);
        var result = code.get(index - 2);
        var origin = code.get(index - 3);
        return guard.getOpcode() == Opcode.IF_EQZ && ((OneRegisterInstruction) guard).getRegisterA() == receiver
            && ((OffsetInstruction) guard).getCodeOffset() > guard.getCodeUnits()
            && result.getOpcode() == Opcode.MOVE_RESULT_OBJECT && ((OneRegisterInstruction) result).getRegisterA() == receiver
            && (origin.getOpcode().name.startsWith("invoke-virtual") || origin.getOpcode().name.startsWith("invoke-interface"))
            && origin instanceof ReferenceInstruction reference && reference.getReference() instanceof MethodReference method
            && method.getReturnType().equals(noteType);
    }

    private static List<ResXmlElement> elements(ResXmlElement owner, String name) {
        List<ResXmlElement> result = new ArrayList<>();
        var matches = owner.getElements(name);
        while (matches.hasNext()) result.add((ResXmlElement) matches.next());
        return result;
    }

    private static ResXmlAttribute androidAttribute(ResXmlElement owner, String name) {
        return one(collect(owner.getAttributes(attribute -> name.equals(attribute.getName())
                && ANDROID_NS.equals(attribute.getUri()))), "Manifest android:" + name);
    }

    private static <T> List<T> collect(Iterator<T> iterator) {
        List<T> values = new ArrayList<>();
        iterator.forEachRemaining(values::add);
        return values;
    }

    private static String androidString(ResXmlElement owner, String name) {
        return androidAttribute(owner, name).getDataAsString();
    }

    private static ResXmlElement component(ResXmlElement application, String tag, String name) {
        return one(elements(application, tag).stream().filter(element -> androidString(element, "name").equals(name)).toList(),
                "Manifest " + tag + " " + name);
    }

    private static String manifestHost(String apk, Map<String, ClassDef> classes) throws IOException {
        var manifest = new ResXmlDocument();
        try (ZipFile zip = new ZipFile(apk); InputStream data = zip.getInputStream(zip.getEntry("AndroidManifest.xml"))) {
            manifest.readBytes(data);
        }
        var root = manifest.getDocumentElement();
        var application = one(elements(root, "application"), "Application in installed manifest");
        var launcher = component(application, "activity", SETTINGS);
        check("X → Русский".equals(androidString(launcher, "label")), "Independent launcher label");
        check(androidAttribute(launcher, "exported").getDataAsBoolean(), "Android launcher can open the dedicated settings activity");
        var filter = one(elements(launcher, "intent-filter"), "Dedicated settings launcher filter");
        check("android.intent.action.MAIN".equals(androidString(one(elements(filter, "action"), "One settings action"), "name")),
                "Settings entry uses the normal Android launcher action");
        check("android.intent.category.LAUNCHER".equals(androidString(one(elements(filter, "category"), "One settings category"), "name")),
                "Settings entry uses the launcher category");
        check(elements(filter, "data").isEmpty(), "Settings entry does not register external data or web handlers");
        check("Landroid/app/Activity;".equals(classes.get(descriptor(SETTINGS)).getSuperclass()), "Settings entry has its own platform Activity");
        var service = component(application, "service", AUTH_SERVICE);
        check(!androidAttribute(service, "exported").getDataAsBoolean(), "Authentication keepalive is private to the installed application");
        check(androidAttribute(service, "foregroundServiceType").getData() == 1, "Manifest declares the bounded dataSync service type");
        check(androidAttribute(service, "stopWithTask").getDataAsBoolean(), "Authentication service is tied to the initiating task");
        check(elements(service, "intent-filter").isEmpty(), "Authentication service has no externally dispatchable filter");
        check("Landroid/app/Service;".equals(classes.get(descriptor(AUTH_SERVICE)).getSuperclass()), "Manifest references the real embedded service");
        Set<String> permissions = new HashSet<>();
        for (var permission : elements(root, "uses-permission")) permissions.add(androidString(permission, "name"));
        for (String required : List.of("INTERNET", "ACCESS_NETWORK_STATE", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC")) {
            check(permissions.contains("android.permission." + required), "Required permission " + required);
        }
        String appName = androidString(application, "name");
        String packageName = root.searchAttributeByName("package").getDataAsString();
        if (appName.startsWith(".")) appName = packageName + appName;
        else if (!appName.contains(".")) appName = packageName + "." + appName;
        return descriptor(appName);
    }

    private static String descriptor(String name) { return "L" + name.replace('.', '/') + ";"; }

    private static void validateStartup(String host, Map<String, ClassDef> patched) {
        ClassDef application = patched.get(host);
        check(application != null, "Manifest resolves the initialized application class");
        Method start = one(methods(application).stream().filter(method -> method.getName().equals("onCreate")
                && signature(method).isEmpty() && method.getReturnType().equals("V")).toList(), "Application.onCreate");
        List<Instruction> instructions = code(start);
        var init = one(instructions.stream().filter(instruction -> calls(instruction, "initialize")).toList(),
                "Exactly one translator initialization in the host Application");
        check(operands(init).equals(List.of(start.getImplementation().getRegisterCount() - 1)),
                "Translator is initialized from the actual application receiver");
        validate(start, patched);
        // A combined Piko APK may also initialize its own extension. The translator must not
        // duplicate any of these calls or need their settings/Utils objects.
        Set<String> managed = Set.of(
                "Lapp/morphe/extension/shared/Utils;->setContext(Landroid/content/Context;)V",
                "Lapp/morphe/extension/newx/utils/NewXUtils;->initialize(Landroid/content/Context;)V",
                "Lapp/morphe/extension/newx/settings/NewXSettingsHost;->install()V",
                "Lapp/morphe/extension/crimera/settings/SettingsRegistry;->load()V");
        Set<String> seen = new HashSet<>();
        for (Instruction instruction : instructions) if (instruction instanceof ReferenceInstruction reference) {
            String call = reference.getReference().toString();
            if (managed.contains(call)) check(seen.add(call), "No duplicate companion startup call " + call);
        }
    }

    private static String memberSignature(Reference member) { return member.toString().split("->", 2)[1]; }

    private static Member resolveMember(ClassDef owner, Reference requested, Map<String, ClassDef> classes, Set<String> seen) {
        if (owner == null || !seen.add(owner.getType())) return null;
        String signature = memberSignature(requested);
        if (requested instanceof MethodReference method) {
            for (Method candidate : owner.getMethods()) if (memberSignature(candidate).equals(signature)) return candidate;
            if (method.getName().equals("<init>")) return null;
        } else {
            for (Field candidate : owner.getFields()) if (memberSignature(candidate).equals(signature)) return candidate;
        }
        Member inherited = resolveMember(classes.get(owner.getSuperclass()), requested, classes, seen);
        if (inherited != null) return inherited;
        for (String contract : owner.getInterfaces()) {
            inherited = resolveMember(classes.get(contract), requested, classes, seen);
            if (inherited != null) return inherited;
        }
        return null;
    }

    private static boolean accessible(String caller, String owner, int flags, Map<String, ClassDef> classes) {
        if (AccessFlags.PUBLIC.isSet(flags) || caller.equals(owner)) return true;
        if (AccessFlags.PRIVATE.isSet(flags)) return false;
        if (caller.substring(0, caller.lastIndexOf('/') + 1).equals(owner.substring(0, owner.lastIndexOf('/') + 1))) return true;
        if (AccessFlags.PROTECTED.isSet(flags)) {
            for (ClassDef current = classes.get(caller); current != null; current = classes.get(current.getSuperclass())) {
                if (owner.equals(current.getSuperclass())) return true;
            }
        }
        return false;
    }

    private static boolean platform(String type) {
        return type.startsWith("Landroid/") || type.startsWith("Ljava/") || type.startsWith("Ljavax/")
                || type.startsWith("Lorg/json/") || type.startsWith("Ldalvik/") || type.startsWith("Llibcore/");
    }

    private static boolean platformInheritance(ClassDef type, Map<String, ClassDef> classes) {
        for (String parent = type.getSuperclass(); parent != null;) {
            ClassDef inherited = classes.get(parent);
            if (inherited == null) return platform(parent) && !parent.equals("Ljava/lang/Object;");
            parent = inherited.getSuperclass();
        }
        return false;
    }

    private static boolean inheritedJavaField(ClassDef type, FieldReference reference, Map<String, ClassDef> classes,
                                              boolean staticAccess) {
        String parent = type.getSuperclass();
        Set<String> visited = new HashSet<>();
        while (parent != null && visited.add(parent) && classes.containsKey(parent)) parent = classes.get(parent).getSuperclass();
        if (parent == null || !parent.startsWith("Ljava/")) return false;
        try {
            for (Class<?> owner = Class.forName(parent.substring(1, parent.length() - 1).replace('/', '.'), false, null);
                 owner != null; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    int flags = field.getModifiers();
                    if (field.getName().equals(reference.getName()) && field.getType().descriptorString().equals(reference.getType())) {
                        return java.lang.reflect.Modifier.isStatic(flags) == staticAccess &&
                                (java.lang.reflect.Modifier.isPublic(flags) || java.lang.reflect.Modifier.isProtected(flags));
                    }
                }
            }
        } catch (ClassNotFoundException ignored) {
            return false;
        }
        return false;
    }

    private static String target(Reference reference) {
        if (reference instanceof MethodReference method) return method.getDefiningClass();
        if (reference instanceof FieldReference field) return field.getDefiningClass();
        if (reference instanceof TypeReference type) return type.getType();
        return "";
    }

    private static String componentType(String type) {
        int component = 0;
        while (component < type.length() && type.charAt(component) == '[') component++;
        return type.substring(component);
    }

    private static int validateLinkage(Map<String, ClassDef> patched) {
        int references = 0;
        for (ClassDef owner : patched.values()) {
            boolean translator = owner.getType().startsWith(RUNTIME);
            if (translator) {
                String parent = owner.getSuperclass();
                check(parent == null || parent.startsWith(RUNTIME) || platform(parent),
                        "Runtime inheritance has no dependency on another patch bundle: " + owner.getType());
            }
            for (Method caller : owner.getMethods()) {
                if (caller.getImplementation() == null) continue;
                for (Instruction instruction : caller.getImplementation().getInstructions()) {
                    if (!(instruction instanceof ReferenceInstruction entry)) continue;
                    Reference reference = entry.getReference();
                    String receiverType = target(reference);
                    String type = componentType(receiverType);
                    if ((!translator && !type.startsWith(RUNTIME)) || type.length() <= 1) continue;
                    references++;
                    if (translator) check(!type.startsWith("Lapp/morphe/extension/") && !type.startsWith("Lapp/crimera/"),
                            "Independent runtime link " + caller + " -> " + reference);
                    ClassDef targetOwner = patched.get(type);
                    if (targetOwner == null) {
                        check(platform(type), "Missing injected class: " + caller + " -> " + reference);
                        continue;
                    }
                    check(accessible(owner.getType(), type, targetOwner.getAccessFlags(), patched),
                            "Inaccessible linked class: " + caller + " -> " + reference);
                    if (!receiverType.equals(type) && reference instanceof MethodReference method) {
                        check(method.getName().equals("clone") && method.getParameterTypes().isEmpty()
                                && method.getReturnType().equals("Ljava/lang/Object;")
                                && instruction.getOpcode().name.startsWith("invoke-virtual"),
                                "Array member call is the Dalvik clone intrinsic: " + caller + " -> " + reference);
                        continue;
                    }
                    if (!(reference instanceof MethodReference || reference instanceof FieldReference)) continue;
                    Member member = resolveMember(targetOwner, reference, patched, new HashSet<>());
                    String operation = instruction.getOpcode().name;
                    boolean staticAccess = operation.contains("static") || operation.startsWith("sget") || operation.startsWith("sput");
                    if (member == null) {
                        boolean inheritedVirtual = reference instanceof MethodReference method && !method.getName().equals("<init>")
                                && (operation.startsWith("invoke-virtual") || operation.startsWith("invoke-super"))
                                && platformInheritance(targetOwner, patched);
                        boolean javaField = reference instanceof FieldReference field &&
                                inheritedJavaField(targetOwner, field, patched, staticAccess);
                        check(inheritedVirtual || javaField, "Missing injected member: " + caller + " -> " + reference);
                        continue;
                    }
                    check(accessible(owner.getType(), member.getDefiningClass(), member.getAccessFlags(), patched),
                            "Inaccessible injected member: " + caller + " -> " + reference);
                    check(staticAccess == AccessFlags.STATIC.isSet(member.getAccessFlags()),
                            "Static/instance call mismatch: " + caller + " -> " + reference);
                }
            }
        }
        check(references > 0, "Runtime references were inspected");
        return references;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException("Usage: PatchedApkAudit.java original-base.apk patched.apk [other-sources-only.apk]");
        // For a combined selection preserve the same APK patched with only the other
        // sources, including their changes to X's native controllers and renderer.
        Map<String, ClassDef> original = read(args.length == 3 ? args[2] : args[0]), patched = read(args[1]);
        check(!original.containsKey(HOOKS), "The reference APK does not already contain the Russian translator");
        check(patched.containsKey(HOOKS), "Translation runtime present");
        check(!patched.containsKey("Lapp/morphe/extension/newx/translation/TranslationHooks;"),
                "Legacy combined version of the same translator is absent");
        String host = manifestHost(args[1], patched);
        validateStartup(host, patched);
        int links = validateLinkage(patched);
        validateChatGptWireProfile(patched);
        validateOpenedPostPriority(original, patched);
        validateTimelineOrder(original, patched);
        for (String name : Arrays.asList("project","urlValue","urlExpanded","createState","readState","writeState","makeRange","emptyEntities","invokeExpand","bindAdjusted")) {
            List<Method> matches = new ArrayList<>(); for (Method method : patched.get(HOOKS).getMethods()) if (method.getName().equals(name)) matches.add(method);
            Method bridge = one(matches, "Installed bridge " + name);
            check(code(bridge).stream().noneMatch(it -> it.getOpcode() == Opcode.THROW), "Required bridge replaced " + name);
            validate(bridge, patched);
        }
        List<Method> clones = new ArrayList<>(); for (ClassDef owner : patched.values()) for (Method method : owner.getMethods()) if (method.getName().equals("xrussianTranslationOriginalPostText")) clones.add(method);
        Method clone = one(clones, "Preserved native renderer");
        List<Method> sources = new ArrayList<>(); for (Method method : original.get(clone.getDefiningClass()).getMethods()) if (method.getReturnType().equals("V") && signature(method).equals(signature(clone))) sources.add(method);
        Method source = one(sources, "Exact original renderer");
        check(source.getImplementation().getRegisterCount() == clone.getImplementation().getRegisterCount(), "Native renderer register layout preserved");
        List<Instruction> before = code(source), after = code(clone); check(before.size() == after.size(), "Native renderer instruction count preserved");
        for (int i = 0; i < before.size(); i++) {
            check(before.get(i).getOpcode() == after.get(i).getOpcode(), "Native renderer opcode preserved");
            if (before.get(i) instanceof ReferenceInstruction) check(((ReferenceInstruction)before.get(i)).getReference().toString().equals(((ReferenceInstruction)after.get(i)).getReference().toString()), "Native typography and layout reference preserved");
        }
        List<Method> wrappers = new ArrayList<>(); for (Method method : patched.get(source.getDefiningClass()).getMethods()) if (method.getName().equals(source.getName()) && signature(method).equals(signature(source))) wrappers.add(method);
        Method wrapper = one(wrappers, "Post-only display wrapper"); validate(wrapper, patched);
        validateDividerSpacing(wrapper, patched);
        validateColumnLayout(wrapper, patched);
        validateFullExpansion(wrapper, original, patched);
        check(code(wrapper).stream().anyMatch(it -> calls(it, "beforeDisplay")), "Display reads original-source plan");
        check(code(wrapper).stream().anyMatch(it -> calls(it, "fullRange")), "Full translated body uses full range");
        check(code(wrapper).stream().anyMatch(it -> it instanceof WideLiteralInstruction && ((WideLiteralInstruction)it).getWideLiteral() == Integer.MAX_VALUE), "Line limit is positive and unbounded");
        check(code(wrapper).stream().anyMatch(it -> calls(it, "explicitExpansionDefaults")), "Kotlin defaults cannot undo expansion");
        int restarts = 0;
        for (Instruction instruction : code(clone)) if (instruction instanceof ReferenceInstruction) {
            Reference ref = ((ReferenceInstruction)instruction).getReference();
            if (!(ref instanceof MethodReference) || !((MethodReference)ref).getName().equals("<init>")) continue;
            ClassDef candidate = patched.get(((MethodReference)ref).getDefiningClass());
            if (candidate == null || !candidate.getInterfaces().contains("Lkotlin/jvm/functions/Function2;")) continue;
            for (Method method : candidate.getMethods()) if (method.getImplementation() != null) for (Instruction call : code(method)) {
                if (!(call instanceof ReferenceInstruction)) continue;
                Reference target = ((ReferenceInstruction)call).getReference();
                if (!(target instanceof MethodReference)) continue;
                check(!target.toString().equals(source.toString()), "Native body restart must not re-enter the two-body wrapper");
                if (target.toString().equals(clone.toString())) { restarts++; validate(method, patched); }
            }
        }
        check(restarts == 1, "Exactly one native body restart is bound to preserved renderer");
        ClassDef policy = patched.get("Lapp/xrussian/translator/TranslationHooks$EqualityPolicy;");
        check(policy != null && policy.getInterfaces().size() == 1, "State mutation policy bound to native interface");
        int canonicalHooks = 0, adjustedHooks = 0;
        for (ClassDef owner : patched.values()) for (Method method : owner.getMethods()) if (method.getImplementation() != null) {
            boolean canonical = code(method).stream().anyMatch(it -> calls(it, "onCanonical"));
            boolean adjusted = code(method).stream().anyMatch(it -> calls(it, "bindAdjusted"));
            if (canonical || adjusted) { validate(method, patched); if (canonical) canonicalHooks++; if (adjusted) adjustedHooks++; }
        }
        check(canonicalHooks > 0, "Loaded canonical originals are prewarmed"); check(adjustedHooks == 1, "Adjusted captions are bound to originals");
        System.out.println("PASS: " + checks + " manifest and DEX assertions, " + links + " runtime references, "
                + canonicalHooks + " original-post constructors; launcher, startup, native renderer and translation bridges verified");
    }
}
