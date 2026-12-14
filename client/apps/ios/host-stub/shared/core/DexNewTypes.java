package core;

import com.googlecode.d2j.Method;
import com.googlecode.d2j.reader.BaseDexFileReader;
import com.googlecode.d2j.reader.MultiDexFileReader;
import com.googlecode.d2j.reader.Op;
import com.googlecode.d2j.visitors.DexClassVisitor;
import com.googlecode.d2j.visitors.DexCodeVisitor;
import com.googlecode.d2j.visitors.DexFileVisitor;
import com.googlecode.d2j.visitors.DexMethodVisitor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 从 dex 里读出每个方法 {@code new-instance} 的**真实类型**（按出现顺序），
 * 交给 {@link DexJvmFix} 当"真值"用。
 *
 * <p>为什么需要它：{@code DexJvmFix} 的类型反推只能拿到"这个对象被当成谁用"
 * （字段 owner / 被调方法 owner），够修 {@code merge/l/h.d} 那种自成一体的类；
 * 但 {@code merge/y3/m.c} 这类是
 * <pre>
 *   new-instance v0, Lmerge/x3/i;        // 具体实现
 *   invoke-direct {v0}, Ljava/lang/Object;-&gt;&lt;init&gt;()V
 *   invoke-virtual {v0}, Lcom/.../x3/o;-&gt;x(...)    // 但被当成抽象父类 o 用
 * </pre>
 * 反推只会得到抽象类 {@code x3/o}（同一父类下有 4 个子类，猜不出是哪个）。
 * dex 里本来就写着 {@code x3/i}，直接读出来最省事也最准。
 *
 * <p>顺序对齐的前提：d2j 逐条翻译、不改 {@code new-instance} 的顺序与条数；
 * 条数对不上就整方法放弃（{@link DexJvmFix} 里已有同样的兜底）。
 * 只在 iOS 端内转换时可用（dex 字节省在手上），PC 路径仍走纯推断。
 */
public final class DexNewTypes {

    private DexNewTypes() {
    }

    /** dex（或含 classes.dex 的 zip）→ "owner#name+desc" → 按顺序的 new 类型。解析失败返回 null。 */
    public static Map<String, List<String>> of(byte[] dex) {
        if (dex == null || dex.length == 0) return null;
        Map<String, List<String>> out = new HashMap<>();
        try {
            BaseDexFileReader reader = MultiDexFileReader.open(dex);
            reader.accept(new DexFileVisitor() {
                @Override
                public DexClassVisitor visit(int access, String clazz, String superName, String[] itfs) {
                    final String owner = internal(clazz);
                    return new DexClassVisitor() {
                        @Override
                        public DexMethodVisitor visitMethod(int macc, Method m) {
                            final List<String> types = new ArrayList<>();
                            return new DexMethodVisitor() {
                                @Override
                                public DexCodeVisitor visitCode() {
                                    return new DexCodeVisitor() {
                                        @Override
                                        public void visitTypeStmt(Op op, int a, int b, String type) {
                                            if (op == Op.NEW_INSTANCE) types.add(internal(type));
                                        }

                                        @Override
                                        public void visitEnd() {
                                            if (!types.isEmpty()) {
                                                out.put(owner + "#" + m.getName() + m.getDesc(), types);
                                            }
                                        }
                                    };
                                }
                            };
                        }
                    };
                }
            });
        } catch (Throwable t) {
            System.out.println("[dex2jvm] 读 dex 的 new-instance 失败：" + t);
            return null;
        }
        return out;
    }

    /** "Lcom/a/B;" → "com/a/B"。 */
    private static String internal(String type) {
        if (type == null) return null;
        if (type.length() > 2 && type.charAt(0) == 'L' && type.endsWith(";")) {
            return type.substring(1, type.length() - 1);
        }
        return type;
    }
}