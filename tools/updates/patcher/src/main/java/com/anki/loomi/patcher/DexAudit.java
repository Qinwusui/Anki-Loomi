package com.anki.loomi.patcher;

import com.tencent.tinker.android.dex.Dex;
import com.tencent.tinker.android.dex.ProtoId;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.instruction.ReferenceInstruction;
import org.jf.dexlib2.iface.reference.FieldReference;
import org.jf.dexlib2.iface.reference.MethodReference;
import org.jf.dexlib2.iface.reference.TypeReference;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 基于 Tinker 已使用的 dexlib2 检查实际运行时类集合。 */
final class DexAudit {
    private DexAudit() {}

    /** 逐份核对 DEX 有序索引。相同 ID 在不同偏移仍会导致 Android 拒绝加载。 */
    static void structure(byte[] bytes) throws IOException {
        var dex = new Dex(bytes);
        ordered(dex.strings(), "string_ids");
        ordered(dex.typeIds(), "type_ids");
        ordered(dex.fieldIds(), "field_ids");
        ordered(dex.methodIds(), "method_ids");
        // ProtoId.compareTo compares shorties. Android orders the return
        // type first, followed by the actual sequence of parameter type IDs.
        ProtoId prior = null;
        for (var next : dex.protoIds()) {
            if (prior != null && (prior.returnTypeIndex > next.returnTypeIndex ||
                    prior.returnTypeIndex == next.returnTypeIndex &&
                            Arrays.compareUnsigned(parameters(dex, prior), parameters(dex, next)) >= 0)) {
                throw new IllegalArgumentException("proto_ids 乱序或重复");
            }
            prior = next;
        }
    }

    /** @return DEX 原型引用的无符号参数类型索引。 */
    private static short[] parameters(Dex dex, ProtoId proto) {
        return proto.parametersOffset == 0 ? new short[0] : dex.openSection(proto.parametersOffset).readTypeList().types;
    }

    /** DEX 字符串、类型、字段和方法索引都必须严格递增。 */
    static <T extends Comparable<T>> void ordered(List<T> values, String table) {
        T previous = null;
        int index = 0;
        for (var value : values) {
            if (previous != null && previous.compareTo(value) >= 0) {
                throw new IllegalArgumentException(table + "[" + index + "] 乱序或重复");
            }
            previous = value;
            index++;
        }
    }

    /** 启动阶段已经加载的类只能由基准提供。 */
    static boolean loader(String name) {
        return name.startsWith("Lcom/tencent/tinker/loader/") || name.equals("Lcom/anki/loomi/Loomi;")
                || name.equals("Lcom/anki/loomi/update/PatchBoot;");
    }

    /** 将单份原始或还原后的 DEX 计入同一索引，拒绝重复及覆盖启动类。 */
    static void add(Map<String, ClassDef> types, byte[] bytes, boolean patch) {
        var classes = new DexBackedDexFile(Opcodes.forApi(35), bytes).getClasses();
        for (var type : classes) {
            String name = type.getType();
            if ((patch && loader(name)) || types.putIfAbsent(name, type) != null) {
                throw new IllegalArgumentException("重复类或覆盖加载器 " + name);
            }
        }
    }

    /** 逐类比较继承关系、方法、字段及可见性，忽略 DEX 顺序。 */
    static void compare(Map<String, ? extends ClassDef> expected, Map<String, ? extends ClassDef> merged) {
        if (!expected.keySet().equals(merged.keySet())) throw new IllegalArgumentException("合成类集合不匹配");
        expected.forEach((name, type) -> {
            if (!signature(type).equals(signature(merged.get(name)))) {
                throw new IllegalArgumentException("合成类签名不匹配 " + name);
            }
        });
    }

    /** @return 与所在 DEX 和索引位置无关的类签名。 */
    private static String signature(ClassDef type) {
        var members = new TreeSet<String>();
        type.getMethods().forEach(m -> members.add(m + " " + m.getAccessFlags()));
        type.getFields().forEach(f -> members.add(f + " " + f.getAccessFlags()));
        return type.getAccessFlags() + " " + type.getSuperclass() + " " + type.getInterfaces() + " " + members;
    }

    /** 按实际清单注册项检查公开无参构造方法，按成员的实际声明位置检查跨包引用。 */
    static void inspect(Map<String, ? extends ClassDef> types, Set<String> registrars) {
        for (var name : registrars) {
            var type = types.get(name);
            boolean found = false;
            if (type != null && Modifier.isPublic(type.getAccessFlags()) && !Modifier.isAbstract(type.getAccessFlags())) {
                for (var method : type.getMethods()) {
                    if (method.getName().equals("<init>") && method.getParameterTypes().isEmpty()
                            && Modifier.isPublic(method.getAccessFlags())) found = true;
                }
            }
            if (!found) throw new IllegalArgumentException("缺失公开反射入口 " + name);
        }
        // Index public declarations too. A public override or shadowing field
        // terminates resolution before a restricted declaration on its parent.
        Map<String, Integer> members = new HashMap<>();
        for (var type : types.values()) {
            checkType(types, type, type.getSuperclass());
            for (String name : type.getInterfaces()) checkType(types, type, name);
            type.getMethods().forEach(m -> members.put(m.toString(), m.getAccessFlags()));
            type.getFields().forEach(f -> members.put(f.toString(), f.getAccessFlags()));
        }
        for (var type : types.values()) {
            for (var method : type.getMethods()) {
                var body = method.getImplementation();
                if (body == null) continue;
                for (var instruction : body.getInstructions()) {
                    if (!(instruction instanceof ReferenceInstruction reference)) continue;
                    var ref = reference.getReference();
                    String name;
                    if (ref instanceof MethodReference m) name = m.getDefiningClass();
                    else if (ref instanceof FieldReference f) name = f.getDefiningClass();
                    else if (ref instanceof TypeReference t) name = t.getType().replace("[", "");
                    else continue;
                    checkType(types, type, name);
                    if (!(ref instanceof TypeReference) && types.containsKey(name)) {
                        checkMember(types, members, type, name, ref.toString().substring(name.length()));
                    }
                }
            }
        }
    }

    /** 包外引用的类、直接父类和实现的接口都须公开。外部平台类无包内定义。 */
    private static void checkType(Map<String, ? extends ClassDef> types, ClassDef caller, String name) {
        if (name == null) return;
        var target = types.get(name);
        if (target != null && !Modifier.isPublic(target.getAccessFlags())
                && !packageOf(caller.getType()).equals(packageOf(name))) {
            throw new IllegalArgumentException("非法跨包类型 " + caller.getType() + " -> " + name);
        }
    }

    /** 指令可通过子类引用祖先的字段或方法。查找第一个匹配声明后再核对包和继承关系。 */
    private static void checkMember(Map<String, ? extends ClassDef> types, Map<String, Integer> members,
                                    ClassDef caller, String name, String descriptor) {
        for (int i = 0; name != null && i < types.size(); i++) {
            var owner = types.get(name);
            if (owner == null) return;
            Integer access = members.get(name + descriptor);
            if (access != null) {
                if (!Modifier.isPublic(access) && !packageOf(caller.getType()).equals(packageOf(name))
                        && !(Modifier.isProtected(access) && inherits(types, caller, name))) {
                    throw new IllegalArgumentException("非法跨包引用 " + caller.getType() + " -> " + name + descriptor);
                }
                return;
            }
            if (descriptor.startsWith("-><init>(")) return;
            name = owner.getSuperclass();
        }
        // 已查完全部可能的包内定义，只有下一跳仍是已知类型才说明重复访问。
        if (name != null && types.containsKey(name)) throw new IllegalArgumentException("继承链循环 " + name);
    }

    /** @return DEX 描述符中的包名前缀，兼容 R8 移入默认包的类。 */
    private static String packageOf(String name) {
        return name.substring(0, name.lastIndexOf('/') + 1);
    }

    /** 仅允许能沿包内 DEX 继承链证明的跨包 protected 调用。 */
    private static boolean inherits(Map<String, ? extends ClassDef> types, ClassDef caller, String target) {
        for (int i = 0; caller != null && i < types.size(); i++) {
            if (target.equals(caller.getSuperclass())) return true;
            caller = types.get(caller.getSuperclass());
        }
        return false;
    }
}
