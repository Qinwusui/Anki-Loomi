package com.anki.loomi.patcher;

import com.tencent.tinker.android.dex.MethodId;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.immutable.ImmutableField;
import org.jf.dexlib2.immutable.reference.ImmutableFieldReference;
import org.jf.dexlib2.immutable.ImmutableClassDef;
import org.jf.dexlib2.immutable.ImmutableMethod;
import org.jf.dexlib2.immutable.ImmutableMethodImplementation;
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction21c;
import org.jf.dexlib2.immutable.reference.ImmutableTypeReference;
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c;
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertThrows;

/** 直接构造 DEX 的不可变定义，不生成或安装任何 APK。 */
public final class PatchAuditTest {
    private static final String TYPE = "Ldemo/Registrar;";

    /** 分别改变类、构造方法可见性，保证无参反射入口是公开的。 */
    @Test public void reflectiveConstructor() {
        for (int flags : new int[]{0, 1}) {
            var type = type(flags, 1, null);
            var types = Map.of(TYPE, type);
            if (flags == 0) {
                assertThrows(IllegalArgumentException.class, () -> DexAudit.inspect(types, Set.of(TYPE)));
            } else {
                DexAudit.inspect(types, Set.of(TYPE));
            }
        }
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.inspect(Map.of(TYPE, type(1, 0, null)), Set.of(TYPE)));
        assertThrows(IllegalArgumentException.class, () -> DexAudit.inspect(Map.of(), Set.of(TYPE)));
    }

    /** 包内可见类型不能由另一包直接创建。 */
    @Test public void inaccessibleType() {
        var target = type(0, 1, null);
        var caller = type(1, 1, "Lother/Caller;");
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.inspect(Map.of(TYPE, target, caller.getType(), caller), Set.of()));
    }

    /** 目标包与合成包必须包含同样的类与成员可见性。 */
    @Test public void changedSymbols() {
        var expected = Map.of(TYPE, type(1, 1, null));
        DexAudit.compare(expected, Map.of(TYPE, type(1, 1, null)));
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.compare(expected, Map.of(TYPE, type(1, 0, null))));
        assertThrows(IllegalArgumentException.class, () -> DexAudit.compare(expected, Map.of()));
    }

    /** 不同文件偏移仍可指向同一个方法，重复或逆序的索引都必须拒绝。 */
    @Test public void duplicateMethodId() {
        var first = new MethodId(0, 1199, 15067, 35827);
        var duplicate = new MethodId(8, 1199, 15067, 35827);
        var next = new MethodId(8, 1199, 15068, 35827);
        DexAudit.ordered(List.of(first, next), "method_ids");
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.ordered(List.of(first, duplicate), "method_ids"));
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.ordered(List.of(next, first), "method_ids"));
    }

    /** 不相关类不能跨包直接读取 protected 字段。 */
    @Test public void unrelatedProtectedField() {
        var field = new ImmutableField(TYPE, "value", "I", 4, null, null);
        var target = new ImmutableClassDef(TYPE, 1, "Ljava/lang/Object;", null, null, null, List.of(field), null);
        String caller = "Lother/Caller;";
        var body = new ImmutableMethodImplementation(1,
                List.of(new ImmutableInstruction21c(Opcode.SGET, 0, new ImmutableFieldReference(TYPE, "value", "I"))),
                null, null);
        var method = new ImmutableMethod(caller, "read", null, "V", 1, null, body);
        var other = new ImmutableClassDef(caller, 1, "Ljava/lang/Object;", null, null, null, null, List.of(method));
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.inspect(Map.of(TYPE, target, caller, other), Set.of()));
    }

    /** 父类自身需对直接继承者可见，即使继承者不含方法。 */
    @Test public void inaccessibleSuperclass() {
        var parent = type(0, 1, null);
        String child = "Lother/Child;";
        var subclass = new ImmutableClassDef(child, 1, TYPE, null, null, null, null, null);
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.inspect(Map.of(TYPE, parent, child, subclass), Set.of()));
    }

    /** 通过公开子类访问受限成员须按真正的声明类判断，同包子类也不能隐藏父类限制。 */
    @Test public void inheritedProtectedField() {
        var field = new ImmutableField(TYPE, "value", "I", 12, null, null);
        var parent = new ImmutableClassDef(TYPE, 1, "Ljava/lang/Object;", null, null, null, List.of(field), null);
        String child = "Lother/Child;";
        String caller = "Lother/Caller;";
        var subclass = new ImmutableClassDef(child, 1, TYPE, null, null, null, null, null);
        var body = new ImmutableMethodImplementation(1,
                List.of(new ImmutableInstruction21c(Opcode.SGET, 0, new ImmutableFieldReference(child, "value", "I"))),
                null, null);
        var method = new ImmutableMethod(caller, "read", null, "V", 1, null, body);
        var other = new ImmutableClassDef(caller, 1, "Ljava/lang/Object;", null, null, null, null, List.of(method));
        assertThrows(IllegalArgumentException.class, () ->
                DexAudit.inspect(Map.of(TYPE, parent, child, subclass, caller, other), Set.of()));
        var ownField = new ImmutableField(child, "value", "I", 9, null, null);
        var shadow = new ImmutableClassDef(child, 1, TYPE, null, null, null, List.of(ownField), null);
        DexAudit.inspect(Map.of(TYPE, parent, child, shadow, caller, other), Set.of());
    }

    /** 合成元数据必须覆盖基准、补丁和目标内的全部 DEX。 */
    @Test public void incompleteDexSet() {
        var both = Set.of("classes.dex", "classes2.dex");
        var one = Set.of("classes.dex");
        PatchAudit.coverage(both, both, both, both);
        assertThrows(IllegalArgumentException.class, () -> PatchAudit.coverage(one, both, one, one));
        assertThrows(IllegalArgumentException.class, () -> PatchAudit.coverage(one, one, both, one));
        assertThrows(IllegalArgumentException.class, () -> PatchAudit.coverage(one, one, one, both));
        assertThrows(IllegalArgumentException.class, () -> PatchAudit.coverage(both, one, one, one));
    }

    /** 已知类型用尽时，区分平台 Object 方法与再次回到本类。 */
    @Test public void externalSuperclassAfterLastKnownType() {
        var ref = new ImmutableMethodReference(TYPE, "hashCode", List.of(), "I");
        var call = new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, ref);
        var body = new ImmutableMethodImplementation(1, List.of(call), null, null);
        var method = new ImmutableMethod(TYPE, "read", null, "V", 1, null, body);
        var methods = List.of(method);
        var valid = new ImmutableClassDef(TYPE, 1, "Ljava/lang/Object;", null, null, null, null, methods);
        DexAudit.inspect(Map.of(TYPE, valid), Set.of());
        var loop = new ImmutableClassDef(TYPE, 1, TYPE, null, null, null, null, methods);
        assertThrows(IllegalArgumentException.class, () -> DexAudit.inspect(Map.of(TYPE, loop), Set.of()));
    }

    /** 构造一个注册器或调用该注册器的类。 */
    private static ImmutableClassDef type(int flags, int constructor, String caller) {
        var body = caller == null ? null : new ImmutableMethodImplementation(1,
                List.of(new ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, new ImmutableTypeReference(TYPE))),
                null, null);
        var name = caller == null ? TYPE : caller;
        var method = new ImmutableMethod(name, "<init>", null, "V", constructor, null, body);
        return new ImmutableClassDef(name, flags, "Ljava/lang/Object;", null, null, null, null, List.of(method));
    }
}
