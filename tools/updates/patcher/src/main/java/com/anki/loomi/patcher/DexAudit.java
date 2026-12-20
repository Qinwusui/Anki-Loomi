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

    /** 按实际清单注册项检查公开无参构造方法，扫描所有 DEX 中的直接跨包引用。 */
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
        Map<String, Integer> restricted = new HashMap<>();
        for (var type : types.values()) {
            type.getMethods().forEach(m -> {
                if (!Modifier.isPublic(m.getAccessFlags())) restricted.put(m.toString(), m.getAccessFlags());
            });
            type.getFields().forEach(f -> {
                if (!Modifier.isPublic(f.getAccessFlags())) restricted.put(f.toString(), f.getAccessFlags());
            });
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
                    var target = types.get(name);
                    if (target == null || packageOf(type.getType()).equals(packageOf(name))) continue;
                    Integer access = restricted.get(ref.toString());
                    if (!Modifier.isPublic(target.getAccessFlags()) || access != null &&
                            !(Modifier.isProtected(access) && inherits(types, type, name))) {
                        throw new IllegalArgumentException("非法跨包引用 " + type.getType() + " -> " + ref);
                    }
                }
            }
        }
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
