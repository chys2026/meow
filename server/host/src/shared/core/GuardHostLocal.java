package core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 加固载荷的宿主桥（iOS 端内版本，对应 JVM 的 {@code jvm.GuardHost}）。
 *
 * <p>一部分 Guard 载荷（带 {@code merge.SC} / {@code Pan} 的那类）不自己
 * {@code System.load}，而是把宿主当 native 替身：反射
 * {@code InitOrigin.i.getDeclaredMethod(<7 个 U+0AB5>, String.class)} 取字符串明文。
 * 手机端这个 {@code i} 是 {@code lib*guard.so} 经 {@code RegisterNatives} 注册的
 * {@code DexNative}；端内没有能 dlopen 的 Android ELF，就必须塞一个同名方法的普通类，
 * 否则 {@code SC.KJ} 直接 NPE，加密 ext 与加密字符串全空。
 *
 * <p>解密策略与 JVM 一致：<b>先降级返回原值</b>。JVM 端只有当
 * {@code GuardCryptoMain}（unidbg 真跑壳 so）可用时才拿到明文，不可用时同样返回原值，
 * 站点依然能跑 —— 所以端内先保"不 NPE"，真需要逐串解密再挂 native 后端。
 */
public final class GuardHostLocal {

    private GuardHostLocal() {
    }

    public static String decrypt(String s) {
        return s;
    }

    public static String encrypt(String s) {
        return s;
    }

    public static String native_ting_md5(String s) {
        if (s == null) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }

    public static int[] calcResult(int[] arr) {
        return arr;
    }

    /**
     * 载荷反射用的混淆名：7 个 U+0AB5（GUJARATI LETTER VA）。
     * 用 Unicode 转义写，避免源码文件编码在不同机器上把标识符弄坏。
     */
    @SuppressWarnings("checkstyle:MethodName")
    public static String \u0AB5\u0AB5\u0AB5\u0AB5\u0AB5\u0AB5\u0AB5(String s) {
        return decrypt(s);
    }

    /**
     * 把本类挂成 {@code InitOrigin.i}。
     *
     * @return true = 载荷确实需要并已挂上；false = 该载荷不吃这套（没有 setClass / 字段）
     */
    public static boolean install(ClassLoader loader) {
        if (loader == null) return false;
        try {
            Class<?> io = Class.forName("com.github.catvod.spider.InitOrigin", true, loader);
            try {
                Method setClass = io.getMethod("setClass", Class.class);
                setClass.invoke(null, GuardHostLocal.class);
                LogBuffer.info("jar", "端内 Guard：InitOrigin.i = GuardHostLocal（setClass）");
                return true;
            } catch (NoSuchMethodException noMethod) {
                // 老版载荷只有字段，没有 setClass
                try {
                    Field f = io.getField("i");
                    f.set(null, GuardHostLocal.class);
                    LogBuffer.info("jar", "端内 Guard：InitOrigin.i = GuardHostLocal（字段）");
                    return true;
                } catch (Throwable noField) {
                    return false;
                }
            }
        } catch (Throwable t) {
            LogBuffer.warn("jar", "端内 Guard：挂 GuardHostLocal 失败 " + t.getClass().getSimpleName());
            return false;
        }
    }
}
