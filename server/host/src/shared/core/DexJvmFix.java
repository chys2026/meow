package core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 修正 dex2jar（d2j-dex2jar 2.4）的一个翻译缺陷。
 *
 * <p><b>缺陷</b>：dex 里合法的
 * <pre>
 *   new-instance v1, Lmerge/c/e;
 *   invoke-direct {v1}, Ljava/lang/Object;-&gt;&lt;init&gt;()V   // 直接调祖先构造器
 * </pre>
 * 被 d2j 翻成
 * <pre>
 *   new java/lang/Object
 *   dup
 *   invokespecial java/lang/Object.&lt;init&gt;()V
 * </pre>
 * 实例的运行时类型就成了 {@code java.lang.Object}。之后调用 {@code e.f()}、
 * 或把对象塞进 {@code e[]} 时，JVM 直接
 * {@code ArrayStoreException: java.lang.Object}。
 *
 * <p>实测（2026-11-24）：肥猫那版 spider.jar 里 {@code AppDrama} 的
 * detailContent / playerContent / categoryContent 全部中招 ——
 * 表现为 JVM 端「干饭/一碗/再来/行动」能搜不能播，TV 端（直接吃 dex）正常。
 *
 * <p><b>怎么修</b>：d2j 虽然丢了 NEW 的类型，但保留了后续对该对象的
 * {@code invokevirtual/invokeinterface}（owner 就是真实类）。用 ASM 的数据流
 * 给每个 {@code new Object} 打标记，顺着栈/局部变量传播，第一次被当接收者调用时
 * 就记下真实类。
 *
 * <p>只看 invoke 不够：iOS 端（2026-12-14）崩的那批是 {@code merge/l/h.d} 这种
 * 「{@code new Object} 之后直接 {@code putfield} 写自己的字段、一个 invoke 都没有」，
 * 所以 {@code putfield/getfield/putstatic} 的 owner 与 {@code checkcast} 的目标类型
 * 也当成真实类的来源。越界 {@code putfield} 正是把堆踩坏、进而在 Zero 上
 * {@code LinkResolver::resolve_invokevirtual} 崩掉的根因。
 *
 * <p><b>为什么是"改字节"而不是 ASM 重写 class</b>：实测 ASM 的 ClassNode 往返
 * 会改掉 StackMapTable 的形态（d2j 产物本来就靠 {@code -XX:-BytecodeVerificationRemote}
 * 才过校验，重写后连关校验的宽松模式都可能报
 * {@code VerifyError: Expecting a stackmap frame at branch target N}）。
 * 所以这里只把 Code 里 {@code new} 指令的常量池索引改掉 —— **其余字节一个不动**，
 * stackmap 原样保留。
 *
 * <p><b>约束</b>：只有真实类的直接父类是 {@code java/lang/Object} 时才改 ——
 * 这样 {@code new C} 配原来的 {@code Object.<init>} 仍是合法的 super 调用。
 *
 * <p>修补是**尽力而为**：任何异常都不抛出，原 jar 保持不变，转换流程继续。
 */
public final class DexJvmFix {

    private DexJvmFix() {
    }

    /** 一次修补的统计，给调用方打日志用。 */
    public static final class Result {
        public int classes;
        public int sites;
        /** 其中有多少处的真实类型是直接读 dex 得到的（而非推断）。 */
        public int dexSites;
        public int unresolved;

        @Override
        public String toString() {
            return "classes=" + classes + " sites=" + sites + " dex=" + dexSites + " unresolved=" + unresolved;
        }
    }

    /** 原地修补一个 d2j 转换出来的 class jar。返回 null = jar 不可读/不可写。 */
    public static Result patchJar(File jar) {
        return patchJar(jar, null);
    }

    /**
     * 同 {@link #patchJar(File)}，但可以给一份 "方法 → 按顺序的 new-instance 类型"
     * 的真值表（见 {@code core.DexNewTypes}）。有真值时优先用它，推断只作兜底。
     */
    public static Result patchJar(File jar, Map<String, List<String>> dexNewTypes) {
        if (jar == null || !jar.isFile() || jar.length() == 0) return null;
        Result result = new Result();
        try {
            Map<String, byte[]> entries = readAll(jar);
            Map<String, String> superOf = new HashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (!e.getKey().endsWith(".class")) continue;
                try {
                    ClassReader cr = new ClassReader(e.getValue());
                    superOf.put(cr.getClassName(), cr.getSuperName());
                } catch (Throwable ignored) {
                }
            }
            List<String> changed = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String name = e.getKey();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
                try {
                    byte[] fixed = patchClass(e.getValue(), superOf, result, dexNewTypes);
                    if (fixed != null) {
                        changed.add(name);
                        entries.put(name, fixed);
                    }
                } catch (Throwable ignored) {
                    // 单类失败不影响整包
                }
            }
            if (changed.isEmpty()) return result;

            // 相对路径（"x.jar"）时 getParentFile() 是 null，用绝对路径取父目录
            Path tmp = Files.createTempFile(jar.getAbsoluteFile().toPath().getParent(),
                    jar.getName() + ".", ".fix");
            try {
                writeAll(entries, tmp.toFile());
                try {
                    Files.move(tmp, jar.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception moveFail) {
                    Files.deleteIfExists(tmp);
                    return null;
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 修一个 class；没改动返回 null。 */
    private static byte[] patchClass(byte[] bytes, Map<String, String> superOf, Result result,
                                     Map<String, List<String>> dexNewTypes) {
        ClassReader cr = new ClassReader(bytes);
        ClassNode cn = new ClassNode();
        cr.accept(cn, 0);

        ClassFile cf;
        try {
            cf = new ClassFile(bytes);
        } catch (Throwable t) {
            return null;
        }

        boolean changed = false;
        for (MethodNode mn : cn.methods) {
            if (mn.instructions == null || mn.instructions.size() == 0) continue;

            // 1) 方法内所有 NEW 的类型（ASM 侧，按字节码顺序）
            List<TypeInsnNode> newSites = new ArrayList<>();
            List<String> newTypes = new ArrayList<>();
            for (AbstractInsnNode ins = mn.instructions.getFirst(); ins != null; ins = ins.getNext()) {
                if (!(ins instanceof TypeInsnNode) || ins.getOpcode() != Opcodes.NEW) continue;
                newSites.add((TypeInsnNode) ins);
                newTypes.add(((TypeInsnNode) ins).desc);
            }
            if (newSites.isEmpty()) continue;

            /*
             * d2j 的 NEW 分配类型是从 `<init>` 的 owner 反推的，源码里 `new-instance`
             * 的具体类只要没被后续 invoke 咬住就会丢：merge.l.h 那种落成 Object，
             * 枚举落成 java/lang/Enum（`new i1/a` + `Enum.<init>(String,int)`）。
             * 这是"堆越界写"的唯一来源：分配出来的对象比随后 putfield 的字段布局小。
             *
             * <p>但不能照着 dex 逐位覆盖：d2j 自己会插造 dex 里没有的 NEW
             * （字符串拼接的 StringBuilder 等），逐位对齐会整列错开一位，
             * 把 A 的类型写到 B 上（实测这么干反而把结构错从 16 处拉到 134 处）。
             * 所以先按"类型相等"做 LCS 锚点，只在锚点之间长度对得上时配对，
             * 而且只改"d2j 把类型放宽了"的点位（Object / 枚举基类 / 真实父类）。
             */
            List<String> dexTypes = dexNewTypes == null
                    ? null : dexNewTypes.get(cn.name + "#" + mn.name + mn.desc);
            int[] toDex = dexTypes == null ? null : align(dexTypes, newTypes, superOf);

            // 2) 目标类型：dex 真值优先，推断兜底（推断只补"new Object + Object.<init>"）
            Map<Integer, String> byIndex = null;
            List<String> targets = new ArrayList<>(newTypes.size());
            boolean anyTarget = false;
            for (int i = 0; i < newTypes.size(); i++) {
                String cur = newTypes.get(i);
                String real = null;
                boolean fromDex = false;
                int di = toDex == null ? -1 : toDex[i];
                if (di >= 0) {
                    String t = dexTypes.get(di);
                    if (t != null && lostType(t, cur, superOf)) {
                        real = t;
                        fromDex = true;
                    }
                } else if ("java/lang/Object".equals(cur) && plainObjectInit(newSites.get(i))) {
                    if (byIndex == null) byIndex = infer(cn.name, mn);
                    String inf = byIndex.get(mn.instructions.indexOf(newSites.get(i)));
                    /*
                     * 推断只信"直接父类是 Object"的：那种点位保留原来的 Object.<init>
                     * 仍是合法的 super 调用。dex 真值不受这个限制。
                     */
                    if (inf != null && "java/lang/Object".equals(superOf.get(inf))) real = inf;
                }
                if (real == null) {
                    targets.add(null);
                    if ("java/lang/Object".equals(cur)) result.unresolved++;
                    continue;
                }
                targets.add(real);
                anyTarget = true;
                if (fromDex) result.dexSites++;
            }
            if (!anyTarget) continue;

            // 3) 先把 Class 常量池项备好：缺的要追加，追加会把后面的字节整体后移
            List<Integer> cpIndex = new ArrayList<>(targets.size());
            for (String real : targets) {
                cpIndex.add(real == null ? -1 : cf.ensureClass(real));
            }

            // 4) 字节级定位：按顺序把每处 NEW 的常量池索引换掉
            ClassFile.MethodCode code = cf.code(mn.name, mn.desc);
            if (code == null) {
                for (String t : targets) if (t != null) result.unresolved++;
                continue;
            }
            List<Integer> newOffsets = new ArrayList<>();
            cf.collectNewOffsets(code, newOffsets);
            if (newOffsets.size() != targets.size()) {
                // 字节视角与 ASM 视角对不上：整方法不动，避免错位改坏
                for (String t : targets) if (t != null) result.unresolved++;
                continue;
            }
            for (int i = 0; i < newOffsets.size(); i++) {
                if (targets.get(i) == null) continue;
                int cp = cpIndex.get(i);
                if (cp <= 0) {
                    result.unresolved++;
                    continue;
                }
                int off = newOffsets.get(i);
                cf.bytes[off + 1] = (byte) (cp >> 8);
                cf.bytes[off + 2] = (byte) cp;
                result.sites++;
                changed = true;
            }
        }
        if (!changed) return null;
        result.classes++;
        return cf.bytes;
    }

    // ---------------------------------------------------------------- 数据流推断

    /**
     * d2j 是不是把类型放宽了：{@code byteType} 是 {@code dexType} 的祖先
     * （或常见基类）。只有这种点位才允许按 dex 真值改 —— 反过来说，
     * d2j 写出更具体的类型时（它自己造的 StringBuilder 之类）一律不动。
     */
    private static boolean lostType(String dexType, String byteType, Map<String, String> superOf) {
        if (dexType == null || dexType.equals(byteType)) return false;
        if ("java/lang/Object".equals(byteType)) return true;
        String s = dexType;
        for (int k = 0; k < 16 && s != null; k++) {
            s = superOf.get(s);
            if (byteType.equals(s)) return true;
        }
        return "java/lang/Enum".equals(byteType)
                || "java/lang/Exception".equals(byteType)
                || "java/lang/RuntimeException".equals(byteType)
                || "java/lang/Throwable".equals(byteType)
                || "java/lang/Error".equals(byteType);
    }

    /**
     * 按"类型相等"做 LCS 锚点，把 dex 的 new-instance 序列映射到 d2j 的 NEW 序列。
     * 锚点之间长度相等才配对，长度不等（d2j 插了/丢了）整段放弃。
     *
     * @return 长度 = {@code bytes.size()} 的数组，元素是 dex 下标，-1 表示对不上
     */
    private static int[] align(List<String> dex, List<String> bytes, Map<String, String> superOf) {
        int n = dex.size(), m = bytes.size();
        int[] map = new int[m];
        java.util.Arrays.fill(map, -1);
        if (n == 0 || m == 0) return map;
        /*
         * 数量相同 → 直接逐位映射。
         *
         * 踩过（2026-12-14，iOS 玩偶 4K 搜索 AbstractMethodError）：
         * `merge.y3.b#s(y3.g0)` 的 dex 是 [x3/d, x3/r, x3/f]，d2j 产出
         * [x3/r, x3/r, java/lang/Object] —— 数量和顺序都对，只是第 1 处
         * 被放宽成父类 r、第 3 处丢成 Object。纯 LCS 会把唯一的 r 锚在
         * 其中一个 r 上，另一段 [f] vs [r, Object] 长度不等整段放弃，
         * 结果什么都不改；于是 `x3.k.y(x3/p)` 收到一个裸 Object，
         * 端上直接 AbstractMethodError / 更早的 SIGSEGV。
         *
         * 数量相等说明 d2j 既没插造也没漏掉 NEW，1:1 顺序是可靠的；
         * 具体改不改仍然由 lostType() 把关（只认"当前类型是真实类型的祖先"），
         * 所以错位配对的风险仍然拦得住。
         */
        if (n == m) {
            /*
             * 但只有"整条都对得上"才敢用逐位映射：每个位置要么类型相同，
             * 要么 d2j 那个类型是真实类型的祖先（lostType）。只要有一处
             * 对不上（典型是 d2j 插了 StringBuilder、同时又漏掉一个 NEW，
             * 数量正好持平），整条退回 LCS —— 否则会把隔壁的类型写到
             * StringBuilder 上，实测一次就多出 45 个 Method owner 结构错。
             */
            boolean usable = true;
            for (int k = 0; k < m && usable; k++) {
                String d = dex.get(k), b = bytes.get(k);
                usable = d.equals(b) || lostType(d, b, superOf);
            }
            if (usable) {
                for (int k = 0; k < m; k++) map[k] = k;
                return map;
            }
        }
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = dex.get(i).equals(bytes.get(j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        List<int[]> anchors = new ArrayList<>();
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (dex.get(i).equals(bytes.get(j))) {
                anchors.add(new int[]{i, j});
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        int pi = 0, pj = 0;
        for (int[] a : anchors) {
            fillGap(map, pi, a[0], pj, a[1]);
            map[a[1]] = a[0];
            pi = a[0] + 1;
            pj = a[1] + 1;
        }
        fillGap(map, pi, n, pj, m);
        return map;
    }

    private static void fillGap(int[] map, int dFrom, int dTo, int bFrom, int bTo) {
        if (dTo - dFrom != bTo - bFrom) return;
        for (int k = 0; k < dTo - dFrom; k++) map[bFrom + k] = dFrom + k;
    }

    /** 该 NEW 后面紧跟的是不是 "DUP + Object.<init>()V"，即没有类型线索的最小构造。 */
    private static boolean plainObjectInit(TypeInsnNode tn) {
        AbstractInsnNode n1 = nextReal(tn.getNext());
        AbstractInsnNode n2 = n1 == null ? null : nextReal(n1.getNext());
        if (n1 == null || n1.getOpcode() != Opcodes.DUP || !(n2 instanceof MethodInsnNode)) return false;
        MethodInsnNode mi = (MethodInsnNode) n2;
        return mi.getOpcode() == Opcodes.INVOKESPECIAL
                && "java/lang/Object".equals(mi.owner)
                && "<init>".equals(mi.name)
                && "()V".equals(mi.desc);
    }

    /**
     * 数据流推断：给每个 {@code NEW java/lang/Object} 找真实类。
     * 自定义 Interpreter 给 NEW 打 "未初始化(指令下标)" 值，它能被
     * DUP/ASTORE/ALOAD 原样搬运；第一次作为接收者传给 invokevirtual/interface
     * 时，owner 就是真实类。
     */
    private static Map<Integer, String> infer(String owner, MethodNode mn) {
        Map<Integer, String> out = new HashMap<>();
        try {
            new Analyzer<>(new Interp(mn, out)).analyze(owner, mn);
        } catch (Throwable ignored) {
            // 分析失败就用已经收集到的部分
        }
        return out;
    }

    private static final class Uninit extends BasicValue {
        final int offset;

        Uninit(int offset) {
            super(Type.getObjectType("java/lang/Object"));
            this.offset = offset;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Uninit && ((Uninit) o).offset == offset;
        }

        @Override
        public int hashCode() {
            return offset * 31 + 7;
        }
    }

    private static final class Interp extends BasicInterpreter {
        private final Map<Integer, String> out;
        private final MethodNode method;

        Interp(MethodNode method, Map<Integer, String> out) {
            super(Opcodes.ASM9);
            this.method = method;
            this.out = out;
        }

        private BasicValue mark(AbstractInsnNode insn) {
            if (!(insn instanceof TypeInsnNode)) return null;
            TypeInsnNode tn = (TypeInsnNode) insn;
            if (tn.getOpcode() != Opcodes.NEW || !"java/lang/Object".equals(tn.desc)) return null;
            return new Uninit(method.instructions.indexOf(tn));
        }

        @Override
        public BasicValue newOperation(AbstractInsnNode insn)
                throws org.objectweb.asm.tree.analysis.AnalyzerException {
            BasicValue marked = mark(insn);
            return marked != null ? marked : super.newOperation(insn);
        }

        @Override
        public BasicValue unaryOperation(AbstractInsnNode insn, BasicValue value)
                throws org.objectweb.asm.tree.analysis.AnalyzerException {
            /*
             * 只当接收者调用不足以覆盖全部点位：iOS 崩溃那批（merge/l/h.d 等）是
             * 「先 new Object，紧接着 getstatic + putfield 写自己的字段」，一次
             * invoke 都没有。字段访问的 owner 同样是真实类，一样能反推。
             */
            if (value instanceof Uninit) {
                if (insn.getOpcode() == Opcodes.GETFIELD || insn.getOpcode() == Opcodes.PUTSTATIC) {
                    FieldInsnNode fi = (FieldInsnNode) insn;
                    if (!"java/lang/Object".equals(fi.owner)) {
                        out.put(((Uninit) value).offset, fi.owner);
                    }
                } else if (insn.getOpcode() == Opcodes.CHECKCAST) {
                    out.put(((Uninit) value).offset, ((TypeInsnNode) insn).desc);
                }
            }
            BasicValue r = super.unaryOperation(insn, value);
            if (value instanceof Uninit && r == value) return BasicValue.REFERENCE_VALUE;
            return r;
        }

        @Override
        public BasicValue binaryOperation(AbstractInsnNode insn, BasicValue value1, BasicValue value2)
                throws org.objectweb.asm.tree.analysis.AnalyzerException {
            if (insn.getOpcode() == Opcodes.PUTFIELD && value1 instanceof Uninit) {
                FieldInsnNode fi = (FieldInsnNode) insn;
                if (!"java/lang/Object".equals(fi.owner)) {
                    out.put(((Uninit) value1).offset, fi.owner);
                }
            }
            return super.binaryOperation(insn, value1, value2);
        }

        @Override
        public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> values)
                throws org.objectweb.asm.tree.analysis.AnalyzerException {
            if (insn instanceof MethodInsnNode && !values.isEmpty()) {
                MethodInsnNode mi = (MethodInsnNode) insn;
                boolean instanceCall = mi.getOpcode() == Opcodes.INVOKEVIRTUAL
                        || mi.getOpcode() == Opcodes.INVOKEINTERFACE
                        || mi.getOpcode() == Opcodes.INVOKESPECIAL;
                if (instanceCall) {
                    BasicValue recv = values.get(0);
                    if (recv instanceof Uninit && !"java/lang/Object".equals(mi.owner)
                            && !"<init>".equals(mi.name)) {
                        out.put(((Uninit) recv).offset, mi.owner);
                    }
                }
            }
            return super.naryOperation(insn, values);
        }

        @Override
        public BasicValue merge(BasicValue v1, BasicValue v2) {
            if (v1 instanceof Uninit && v2 instanceof Uninit) {
                return ((Uninit) v1).offset == ((Uninit) v2).offset ? v1 : BasicValue.REFERENCE_VALUE;
            }
            if (v1 instanceof Uninit || v2 instanceof Uninit) return BasicValue.REFERENCE_VALUE;
            return super.merge(v1, v2);
        }
    }

    // ---------------------------------------------------------------- 极简 class 文件解析（只读 Code + 常量池）

    /** 只解析到"能定位 Code 字节与常量池 Class 项"的程度。 */
    private static final class ClassFile {
        byte[] bytes;
        int cpCount;
        int cpEnd;
        int[] tag;
        int[] a;
        String[] utf8;
        final Map<String, Integer> classIndexByName = new HashMap<>();
        final Map<String, MethodCode> codeByNameDesc = new HashMap<>();

        static final class MethodCode {
            String name, desc;
            int codeOffset;
            int codeLength;
        }

        ClassFile(byte[] b) {
            this.bytes = b;
            Cursor c = new Cursor();
            if (u4(c) != 0xCAFEBABEL) throw new IllegalStateException("not class");
            u2(c);
            u2(c);
            cpCount = u2(c);
            tag = new int[cpCount];
            a = new int[cpCount];
            utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int t = u1(c);
                tag[i] = t;
                switch (t) {
                    case 1: {
                        int len = u2(c);
                        utf8[i] = new String(bytes, c.pos, len, StandardCharsets.UTF_8);
                        a[i] = c.pos;
                        c.pos += len;
                        break;
                    }
                    case 7:
                        a[i] = u2(c);
                        break;
                    case 8:
                    case 16:
                    case 19:
                    case 20:
                        u2(c);
                        break;
                    case 15:
                        u1(c);
                        u2(c);
                        break;
                    case 3:
                    case 4:
                    case 9:
                    case 10:
                    case 11:
                    case 12:
                    case 17:
                    case 18:
                        u4(c);
                        break;
                    case 5:
                    case 6:
                        u4(c);
                        u4(c);
                        i++; // long/double 占两个槽
                        break;
                    default:
                        throw new IllegalStateException("cp tag " + t);
                }
            }
            for (int i = 1; i < cpCount; i++) {
                if (tag[i] == 7) {
                    String n = utf8[a[i]];
                    if (n != null) classIndexByName.putIfAbsent(n, i);
                }
            }
            this.cpEnd = c.pos;
            u2(c); // access
            u2(c); // this
            u2(c); // super
            int ifCount = u2(c);
            c.pos += ifCount * 2;
            skipMembers(c);
            int mCount = u2(c);
            for (int i = 0; i < mCount; i++) {
                u2(c); // flags
                int nameIdx = u2(c);
                int descIdx = u2(c);
                String name = utf8[nameIdx];
                String desc = utf8[descIdx];
                int attrCount = u2(c);
                MethodCode mc = null;
                for (int k = 0; k < attrCount; k++) {
                    int an = u2(c);
                    int alen = (int) u4(c);
                    int start = c.pos;
                    if ("Code".equals(utf8[an])) {
                        u2(c); // max_stack
                        u2(c); // max_locals
                        int codeLen = (int) u4(c);
                        mc = new MethodCode();
                        mc.name = name;
                        mc.desc = desc;
                        mc.codeOffset = c.pos;
                        mc.codeLength = codeLen;
                    }
                    c.pos = start + alen;
                }
                if (mc != null && name != null && desc != null) codeByNameDesc.put(name + desc, mc);
            }
        }

        MethodCode code(String name, String desc) {
            return codeByNameDesc.get(name + desc);
        }

        int classCpIndex(String internalName) {
            Integer v = classIndexByName.get(internalName);
            return v == null ? -1 : v;
        }

        /**
         * 取（必要时追加）某个内部类的 {@code CONSTANT_Class} 索引。
         *
         * <p>d2j 丢掉类型后，真实类的 Class 项往往根本不在常量池里（它把 NEW 换成了
         * Object）。class 文件里除常量池外没有绝对偏移，所有引用都是索引，所以直接
         * 在常量池末尾追加两项（Utf8 + Class）再整体后移即可 —— 不需要 ASM 重写、
         * 不动 StackMapTable。代价是后面所有已知 Code 偏移要跟着挪。
         */
        int ensureClass(String internalName) {
            Integer old = classIndexByName.get(internalName);
            if (old != null) return old;
            byte[] name = internalName.getBytes(StandardCharsets.UTF_8);
            int utfIdx = cpCount;
            int clsIdx = cpCount + 1;
            int add = 3 + name.length + 3;
            byte[] nb = new byte[bytes.length + add];
            System.arraycopy(bytes, 0, nb, 0, 8);
            nb[8] = (byte) ((cpCount + 2) >> 8);
            nb[9] = (byte) (cpCount + 2);
            System.arraycopy(bytes, 10, nb, 10, cpEnd - 10);
            int p = cpEnd;
            nb[p] = 1;
            nb[p + 1] = (byte) (name.length >> 8);
            nb[p + 2] = (byte) name.length;
            System.arraycopy(name, 0, nb, p + 3, name.length);
            p += 3 + name.length;
            nb[p] = 7;
            nb[p + 1] = (byte) (utfIdx >> 8);
            nb[p + 2] = (byte) utfIdx;
            p += 3;
            System.arraycopy(bytes, cpEnd, nb, p, bytes.length - cpEnd);

            bytes = nb;
            cpCount = clsIdx + 1;
            cpEnd = p;
            tag = java.util.Arrays.copyOf(tag, cpCount);
            a = java.util.Arrays.copyOf(a, cpCount);
            utf8 = java.util.Arrays.copyOf(utf8, cpCount);
            utf8[utfIdx] = internalName;
            tag[utfIdx] = 1;
            tag[clsIdx] = 7;
            a[clsIdx] = utfIdx;
            classIndexByName.put(internalName, clsIdx);
            for (MethodCode mc : codeByNameDesc.values()) mc.codeOffset += add;
            return clsIdx;
        }

        /** 顺序扫出该方法的 {@code new java/lang/Object} 指令偏移。 */
        void collectNewOffsets(MethodCode mc, List<Integer> out) {
            int end = mc.codeOffset + mc.codeLength;
            int p = mc.codeOffset;
            while (p < end) {
                int op = bytes[p] & 0xFF;
                if (op == 0xBB) {
                    out.add(p);
                    p += 3;
                    continue;
                }
                int len = insnLength(p, mc.codeOffset);
                p += len <= 0 ? 1 : len;
            }
        }

        private int insnLength(int p, int codeStart) {
            int op = bytes[p] & 0xFF;
            if (op <= 0x0F) return 1;
            switch (op) {
                case 0x10: return 2;
                case 0x11: return 3;
                case 0x12: return 2;
                case 0x13:
                case 0x14: return 3;
                case 0x15:
                case 0x16:
                case 0x17:
                case 0x18:
                case 0x19: return 2;
                case 0x36:
                case 0x37:
                case 0x38:
                case 0x39:
                case 0x3A: return 2;
                case 0x84: return 3;
                case 0x99: case 0x9A: case 0x9B: case 0x9C: case 0x9D: case 0x9E:
                case 0x9F: case 0xA0: case 0xA1: case 0xA2: case 0xA3: case 0xA4:
                case 0xA5: case 0xA6: case 0xA7: case 0xA8: return 3;
                case 0xA9: return 2;
                case 0xAA: {
                    int q = align4(p + 1, codeStart);
                    int low = i4(q + 4);
                    int high = i4(q + 8);
                    return (q - p) + 12 + (high - low + 1) * 4;
                }
                case 0xAB: {
                    int q = align4(p + 1, codeStart);
                    int npairs = i4(q + 4);
                    return (q - p) + 8 + npairs * 8;
                }
                case 0xB2: case 0xB3: case 0xB4: case 0xB5:
                case 0xB6: case 0xB7: case 0xB8: return 3;
                case 0xB9:
                case 0xBA: return 5;
                case 0xBB: return 3;
                case 0xBC: return 2;
                case 0xBD: return 3;
                case 0xC0:
                case 0xC1: return 3;
                case 0xC4: {
                    int next = bytes[p + 1] & 0xFF;
                    return next == 0x84 ? 6 : 4;
                }
                case 0xC5: return 4;
                case 0xC6:
                case 0xC7: return 3;
                case 0xC8:
                case 0xC9: return 5;
                default:
                    return 1;
            }
        }

        private static int align4(int q, int start) {
            int rel = q - start;
            int pad = (4 - (rel & 3)) & 3;
            return q + pad;
        }

        private int i4(int p) {
            return ((bytes[p] & 0xFF) << 24) | ((bytes[p + 1] & 0xFF) << 16)
                    | ((bytes[p + 2] & 0xFF) << 8) | (bytes[p + 3] & 0xFF);
        }

        private final class Cursor {
            int pos;
        }

        private int u1(Cursor c) {
            return bytes[c.pos++] & 0xFF;
        }

        private int u2(Cursor c) {
            int v = ((bytes[c.pos] & 0xFF) << 8) | (bytes[c.pos + 1] & 0xFF);
            c.pos += 2;
            return v;
        }

        private long u4(Cursor c) {
            long v = ((long) (bytes[c.pos] & 0xFF) << 24) | ((bytes[c.pos + 1] & 0xFF) << 16)
                    | ((bytes[c.pos + 2] & 0xFF) << 8) | (bytes[c.pos + 3] & 0xFF);
            c.pos += 4;
            return v;
        }

        private void skipMembers(Cursor c) {
            int n = u2(c);
            for (int i = 0; i < n; i++) {
                u2(c);
                u2(c);
                u2(c);
                int attrs = u2(c);
                for (int k = 0; k < attrs; k++) {
                    u2(c);
                    int len = (int) u4(c);
                    c.pos += len;
                }
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static AbstractInsnNode nextReal(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    private static Map<String, byte[]> readAll(File jar) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    entries.put(e.getName(), readFully(in));
                }
            }
        }
        return entries;
    }

    private static byte[] readFully(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static void writeAll(Map<String, byte[]> entries, File out) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out.toPath()))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                ZipEntry ze = new ZipEntry(e.getKey());
                ze.setTime(0);
                zos.putNextEntry(ze);
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
    }
}
