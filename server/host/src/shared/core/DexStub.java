package core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 给 d2j 翻不出来的坏类补**占位实现**，切断"一个坏类带走整包"的级联。
 *
 * <p><b>为什么需要</b>：2026-12-15 的「初忆」源（66 站）在 iPhone 上站点全空。
 * 根因是 dex2jar 对 {@code com/github/catvod/bean/bili/ۣ۠ۢۧ} 这个 Unicode 混淆类
 * 写出了坏常量池（{@code ClassFormatError: Illegal UTF8 string}），
 * {@link Dex2Jvm} 只好把整类剔掉。可这个类是混淆器生成的**字符串解码器**，
 * {@code PySite.<clinit>} 里就用它解两个 UA 常量：
 * <pre>
 *   invokestatic bili.&lt;obf&gt;.():[S           // 取它自己的密钥表
 *   invokestatic bili.&lt;obf&gt;.([SIII)String  // 解 UA_M / UA_PC
 * </pre>
 * 类被删 → {@code PySite} 静态初始化抛 {@code ExceptionInInitializerError}
 * → 40 个继承 {@code PySite} 的站点全部 {@code NoClassDefFoundError}，
 * 前端看到的就是"导入成功、站点全空"。Android 端不受影响：那边走
 * {@code DexClassLoader} 直接吃 dex，坏的是 d2j 的翻译，不是 dex 本身。
 *
 * <p><b>怎么补</b>：坏类在 class 形态下已经不可恢复（常量池长度被写错，后续条目
 * 全部错位），要精确还原得回到 dex 重做一遍翻译。但"被删掉的类"只在**其它类的
 * 常量池引用**里出现，所以能精确知道它被用到了哪些方法/字段，照着签名补齐：
 * <ul>
 *   <li>普通方法：返回默认值（null/0/false）的壳；</li>
 *   <li>{@code static String ([SIII)}：这批混淆包的字符串解码器形态固定
 *       （{@code c[k] = key[off+k] ^ seed}），照原样实现，UA 等常量**真实可解**；</li>
 *   <li>{@code static int ()}：防混淆"守卫计数器"，按引用方的比较方向反推一个
 *       能走通真实分支的常数，否则调用方会拿到 null 造成 NPE。</li>
 * </ul>
 * 验证（初忆源 94 个 spider 类）：类校验 448/448 通过，80 个可实例化成功，
 * 余 14 个是私有构造/抽象/无空参构造等测试侧限制，非坏类导致。
 *
 * <p><b>为什么从引用方取签名</b>：坏类自己解析不了，dex 里的方法表又要另写
 * 一套 dex 解析器。而引用方的常量池是好的，且**只登记了真正用到的成员**——
 * 按它生成刚好够链接，不多不少。
 */
public final class DexStub {

    private DexStub() {
    }

    /** 结果：补了几个类、几个方法、几个字段。 */
    public static final class Result {
        public int classes;
        public int methods;
        public int fields;

        @Override
        public String toString() {
            return "stub=" + classes + " methods=" + methods + " fields=" + fields;
        }
    }

    /** 一个待补的类：内部名 + 需要的方法/字段。 */
    private static final class Shape {
        final String owner;
        boolean isInterface;
        boolean needsCtor;
        /** key = name + desc（静态方法另存一份，避免同签名静态/实例冲突）。 */
        final Map<String, Boolean> methods = new LinkedHashMap<>();
        final Map<String, Boolean> fields = new LinkedHashMap<>();
        /**
         * 防混淆用的"计数器"方法（{@code static int f()}）被哪些比较指令用过。
         * 引用方典型写法是 {@code if (dead.f() < 0) return 真值; return null;}
         * ——跳转成立那支才是真实业务，所以按比较方向给个满足条件的返回值，
         * 守卫才会走对分支。key = 方法名，value = 6 种比较各自的出现次数。
         * 用计数而不是集合：同一方法偶尔会被两种相反的写法引用，取多数即可。
         */
        final Map<String, int[]> counterOps = new LinkedHashMap<>();

        Shape(String owner) {
            this.owner = owner;
        }
    }

    /**
     * 给被剔除的类补占位实现，就地改写 jar。
     *
     * @param jar     已经剔除过坏类的 jar
     * @param removed 被剔除的条目名（如 {@code com/github/catvod/bean/bili/xx.class}）
     */
    public static Result fill(File jar, List<String> removed) {
        Result r = new Result();
        if (jar == null || !jar.isFile() || removed == null || removed.isEmpty()) return r;

        Set<String> dead = new HashSet<>();
        for (String e : removed) {
            if (e != null && e.endsWith(".class")) {
                dead.add(e.substring(0, e.length() - 6));
            }
        }
        if (dead.isEmpty()) return r;

        Map<String, Shape> shapes = new LinkedHashMap<>();
        try (ZipFile z = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class") || dead.contains(
                        e.getName().substring(0, e.getName().length() - 6))) {
                    continue;
                }
                try (InputStream in = z.getInputStream(e)) {
                    collect(new ClassReader(in.readAllBytes()), dead, shapes);
                } catch (Throwable ignored) {
                    // 单个类读不动不影响整体：它引用不到坏类就不用补
                }
            }
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "占位类扫描失败（保留原 jar）: " + t.getClass().getSimpleName());
            return r;
        }
        if (shapes.isEmpty()) return r;

        File tmp = null;
        File abs = jar.getAbsoluteFile();
        try {
            tmp = Files.createTempFile(abs.toPath().getParent(), abs.getName() + ".", ".stub").toFile();
            try (ZipFile z = new ZipFile(jar);
                 ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp.toPath()))) {
                Enumeration<? extends ZipEntry> en = z.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    String en2 = e.getName();
                    // 坏类若还在 jar 里就别复制，避免与原条目重名
                    if (en2.endsWith(".class")
                            && dead.contains(en2.substring(0, en2.length() - 6))) {
                        continue;
                    }
                    ZipEntry copy = new ZipEntry(e.getName());
                    if (e.getTime() >= 0) copy.setTime(e.getTime());
                    out.putNextEntry(copy);
                    if (!e.isDirectory()) {
                        try (InputStream in = z.getInputStream(e)) {
                            in.transferTo(out);
                        }
                    }
                    out.closeEntry();
                }
                for (Shape s : shapes.values()) {
                    ZipEntry add = new ZipEntry(s.owner + ".class");
                    out.putNextEntry(add);
                    out.write(render(s));
                    out.closeEntry();
                    r.classes++;
                    r.methods += s.methods.size();
                    r.fields += s.fields.size();
                }
            }
            Files.move(tmp.toPath(), abs.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable t) {
            LogBuffer.warn("dex2jvm", "占位类写入失败（保留原 jar）: " + t.getClass().getSimpleName());
            return new Result();
        } finally {
            if (tmp != null) tmp.delete();
        }
        LogBuffer.warn("dex2jvm", "坏类已补占位实现 " + r
                + "（含字符串解码器与守卫计数器，站点可加载）");
        return r;
    }

    /** 扫一个类，登记它对坏类的引用。 */
    private static void collect(ClassReader cr, Set<String> dead, Map<String, Shape> shapes) {
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                    /** 上一条指令是坏类的 static int 计数器时，记住它等比较指令。 */
                    private Shape pendingShape;
                    private String pendingName;

                    @Override
                    public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
                        pendingShape = null;
                        pendingName = null;
                        if (!dead.contains(owner)) return;
                        Shape s = shape(owner);
                        if (op == Opcodes.INVOKEINTERFACE) s.isInterface = true;
                        boolean statik = op == Opcodes.INVOKESTATIC;
                        s.methods.put(n + d + (statik ? "#s" : "#i"), statik);
                        if (!statik && "<init>".equals(n)) s.needsCtor = true;
                        if (statik && "()I".equals(d)) {
                            pendingShape = s;
                            pendingName = n;
                        }
                    }

                    @Override
                    public void visitJumpInsn(int op, Label label) {
                        if (pendingShape != null) {
                            int idx = -1;
                            switch (op) {
                                case Opcodes.IFLT: idx = 0; break;
                                case Opcodes.IFGE: idx = 1; break;
                                case Opcodes.IFLE: idx = 2; break;
                                case Opcodes.IFGT: idx = 3; break;
                                case Opcodes.IFEQ: idx = 4; break;
                                case Opcodes.IFNE: idx = 5; break;
                                default: break;
                            }
                            if (idx >= 0) {
                                int[] arr = pendingShape.counterOps.get(pendingName);
                                if (arr == null) {
                                    arr = new int[6];
                                    pendingShape.counterOps.put(pendingName, arr);
                                }
                                arr[idx]++;
                            }
                            pendingShape = null;
                            pendingName = null;
                        }
                    }

                    // 计数器结果没直接进比较就不猜了
                    @Override
                    public void visitInsn(int op) {
                        pendingShape = null;
                        pendingName = null;
                    }

                    @Override
                    public void visitVarInsn(int op, int var) {
                        pendingShape = null;
                        pendingName = null;
                    }

                    @Override
                    public void visitIntInsn(int op, int operand) {
                        pendingShape = null;
                        pendingName = null;
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        pendingShape = null;
                        pendingName = null;
                    }

                    @Override
                    public void visitFieldInsn(int op, String owner, String n, String d) {
                        pendingShape = null;
                        pendingName = null;
                        if (!dead.contains(owner)) return;
                        Shape s = shape(owner);
                        boolean statik = op == Opcodes.GETSTATIC || op == Opcodes.PUTSTATIC;
                        s.fields.put(n + "#" + d + (statik ? "#s" : "#i"), statik);
                    }

                    @Override
                    public void visitTypeInsn(int op, String type) {
                        if (!dead.contains(type)) return;
                        Shape s = shape(type);
                        if (op == Opcodes.NEW) s.needsCtor = true;
                    }
                };
            }

            private Shape shape(String owner) {
                Shape s = shapes.get(owner);
                if (s == null) {
                    s = new Shape(owner);
                    shapes.put(owner, s);
                }
                return s;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    /** 把 Shape 渲染成 class 字节。 */
    private static byte[] render(Shape s) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        int access = Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER;
        if (s.isInterface) {
            access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
        } else if (!s.methods.isEmpty() || !s.fields.isEmpty()) {
            access |= Opcodes.ACC_FINAL;
        }
        cw.visit(Opcodes.V1_6, access, s.owner, null, "java/lang/Object", null);

        if (!s.isInterface) {
            // 无参构造：NEW 出来的实例必须能初始化，否则又是 NoSuchMethodError
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(1, 1);
            mv.visitEnd();
        }

        for (Map.Entry<String, Boolean> e : s.fields.entrySet()) {
            String key = e.getKey();
            boolean statik = e.getValue();
            int hash = key.lastIndexOf('#');
            String desc = key.substring(key.indexOf('#') + 1, hash);
            String name = key.substring(0, key.indexOf('#'));
            FieldVisitor fv = cw.visitField(
                    (statik ? Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC : Opcodes.ACC_PUBLIC),
                    name, desc, null, null);
            fv.visitEnd();
        }

        for (Map.Entry<String, Boolean> e : s.methods.entrySet()) {
            String key = e.getKey();
            boolean statik = e.getValue();
            int hash = key.lastIndexOf('#');
            String full = key.substring(0, hash);   // name + desc
            int paren = full.indexOf('(');
            String name = full.substring(0, paren);
            String desc = full.substring(paren);
            if ("<init>".equals(name)) continue;    // 构造器已单独发

            int flags = Opcodes.ACC_PUBLIC | (statik ? Opcodes.ACC_STATIC : 0);
            if (s.isInterface) flags |= Opcodes.ACC_ABSTRACT;
            MethodVisitor mv = cw.visitMethod(flags, name, desc, null, null);
            if (s.isInterface) {
                mv.visitEnd();
                continue;
            }
            mv.visitCode();
            Type ret = Type.getReturnType(desc);
            // 字符串解码器（这批 Guard 混淆包的公共形态）：char[] c; c[k]=key[off+k]^seed; new String(c)
            // 语义已知且无依赖，直接照原样实现，UA/接口参数就不会退化成 null
            if (statik && "([SIII)Ljava/lang/String;".equals(desc)) {
                emitXorDecode(mv);
                mv.visitEnd();
                continue;
            }
            // 守卫计数器：按引用方的比较方向给个能走通"真值"分支的常数
            if (statik && "()I".equals(desc)) {
                int[] ops = s.counterOps.get(name);
                if (ops != null) {
                    pushInt(mv, counterValue(ops));
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(0, 0);   // 触发 COMPUTE_MAXS/FRAMES 重算
                    mv.visitEnd();
                    continue;
                }
            }
            int slot = statik ? 0 : 1;
            // 参数槽位只为 visitMaxs 算个够用的上界：默认值返回不需要读参数
            for (Type a : Type.getArgumentTypes(desc)) {
                slot += a.getSize();
            }
            switch (ret.getSort()) {
                case Type.VOID:
                    mv.visitInsn(Opcodes.RETURN);
                    break;
                case Type.BOOLEAN:
                case Type.CHAR:
                case Type.BYTE:
                case Type.SHORT:
                case Type.INT:
                    mv.visitInsn(Opcodes.ICONST_0);
                    mv.visitInsn(Opcodes.IRETURN);
                    break;
                case Type.LONG:
                    mv.visitInsn(Opcodes.LCONST_0);
                    mv.visitInsn(Opcodes.LRETURN);
                    break;
                case Type.FLOAT:
                    mv.visitInsn(Opcodes.FCONST_0);
                    mv.visitInsn(Opcodes.FRETURN);
                    break;
                case Type.DOUBLE:
                    mv.visitInsn(Opcodes.DCONST_0);
                    mv.visitInsn(Opcodes.DRETURN);
                    break;
                default:
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitInsn(Opcodes.ARETURN);
                    break;
            }
            mv.visitMaxs(Math.max(2, slot), Math.max(1, slot));
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    /**
     * 生成 {@code static String f(short[] key, int off, int len, int seed)}：
     * 逐字符异或解码。参数槽位 0..3，临时局部 4（char[]）、5（循环变量）。
     */
    private static void emitXorDecode(MethodVisitor mv) {
        Label loop = new Label();
        Label end = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 2);                  // len
        mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_CHAR);
        mv.visitVarInsn(Opcodes.ASTORE, 4);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 5);
        mv.visitLabel(loop);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ILOAD, 2);                  // len
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, end);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ALOAD, 0);                  // short[] key
        mv.visitVarInsn(Opcodes.ILOAD, 1);                  // off
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.SALOAD);
        mv.visitVarInsn(Opcodes.ILOAD, 3);                  // seed
        mv.visitInsn(Opcodes.IXOR);
        mv.visitInsn(Opcodes.I2C);
        mv.visitInsn(Opcodes.CASTORE);
        mv.visitIincInsn(5, 1);
        mv.visitJumpInsn(Opcodes.GOTO, loop);
        mv.visitLabel(end);
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/String");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/String", "<init>", "([C)V", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(6, 6);
    }

    /**
     * 按出现最多的比较方向挑返回值。
     * 注意方向要**反着看**：javac 把 {@code if (c) {真值}} 编译成"条件不成立就跳过"，
     * 所以观测到的跳转成立那支恰恰是"返回 null/降级"的那支。
     * IFLT/IFLE → 真值要求 >=0/&gt;0 → 1；IFGE/IFGT → 真值要求 &lt;0/&lt;=0 → -1；
     * IFEQ → 要求 !=0 → 1；IFNE → 要求 ==0 → 0。全不知道就给 0。
     */
    private static int counterValue(int[] ops) {
        int best = -1;
        for (int i = 0; i < ops.length; i++) {
            if (ops[i] > 0 && (best < 0 || ops[i] > ops[best])) best = i;
        }
        switch (best) {
            case 0:   // IFLT → 真值需 >=0
            case 2:   // IFLE → 真值需 >0
            case 4:   // IFEQ → 真值需 !=0
                return 1;
            case 1:   // IFGE → 真值需 <0
            case 3:   // IFGT → 真值需 <=0
                return -1;
            case 5:   // IFNE → 真值需 ==0
                return 0;
            default:
                return 0;
        }
    }

    /** 生成把 int 常数压栈的指令（含大数走 LDC）。 */
    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) {
            mv.visitInsn(Opcodes.ICONST_0 + v);
        } else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, v);
        } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, v);
        } else {
            mv.visitLdcInsn(v);
        }
    }

    /** 供测试/诊断：某个类名是否像"坏类"（含非 ASCII 的混淆名）。 */
    static boolean isObfuscated(String internalName) {
        for (int i = 0; i < internalName.length(); i++) {
            if (internalName.charAt(i) > 127) return true;
        }
        return false;
    }

    /** 列出 jar 里所有含非 ASCII 名的类（诊断"这批混淆源可能降级"用）。 */
    public static List<String> obfuscatedClasses(File jar) {
        List<String> out = new ArrayList<>();
        try (ZipFile z = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.endsWith(".class")) {
                    String cn = n.substring(0, n.length() - 6);
                    if (isObfuscated(cn)) out.add(cn);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 仅用于本地验证脚本：把若干 class 直接写进目录。 */
    static void writeToDir(Map<String, byte[]> classes, File dir) throws Exception {
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            File f = new File(dir, e.getKey() + ".class");
            File p = f.getParentFile();
            if (p != null && !p.exists() && !p.mkdirs()) throw new java.io.IOException("mkdir " + p);
            try (OutputStream o = Files.newOutputStream(f.toPath())) {
                o.write(e.getValue());
            }
        }
    }

    }