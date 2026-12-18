package com.meow.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import androidx.media3.common.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * 轻量弹幕层（Canvas 自绘）。
 *
 * <p>为什么自己画而不是引库：media3 至今没有官方 DanmakuView（1.9.0 的
 * media3-ui / media3-ui-compose 里都没有 danmaku 类），而 B 站的
 * DanmakuFlameMaster 只发在 jitpack、老且与 ExoPlayer 无集成。这里只需要
 * 「滚动 + 顶/底静态」两种模式，自绘 300 行可控、零依赖。
 *
 * <p>与播放器的关系：只读 {@link Player#getCurrentPosition()}，不控制播放。
 * 位置跳变 > 2.5 秒视为 seek，清空在场弹幕重新开始，避免"拖完进度弹幕
 * 一次性糊满屏"。
 *
 * <p>2026-12-18 与网页 DanmakuRenderer 对齐：字号（窄屏/矮屏补偿）、
 * 车道高度/数量、显示区域/透明度 autoFit、顶/底静态弹幕位置与遮挡、
 * 长弹幕加速与追尾判定；不再使用旧的 h/32、固定预留行与
 * 350ms 投放间隔。
 */
public class DanmakuOverlay extends View {

    /** 一条弹幕。mode 用 B 站约定：1/2/3 滚动，4 底部，5 顶部。 */
    public static class Item {
        final long timeMs;
        final String text;
        final int mode;
        final int color;

        public Item(long timeMs, String text, int mode, int color) {
            this.timeMs = timeMs;
            this.text = text == null ? "" : text;
            this.mode = mode;
            this.color = color;
        }
    }

    /** 控制栏可见时让路：弹幕盖在控件上很难看 */
    public interface ControllerProbe {
        boolean visible();
    }

    private static final long STATIC_MS = 4_000L;
    private static final long SPAWN_WINDOW_MS = 1_200L;
    /** 同时在场硬上限，与网页 MAX_ACTIVE 一致 */
    private static final int MAX_ACTIVE = 120;
    /** 文字上下/左右留白（网页 spritePadY/spritePadX = 4） */
    private static final float SPRITE_PAD_Y = 4f;
    private static final float SPRITE_PAD_X = 4f;
    /** 同轨/静态弹幕避让横向间隙（网页 pickLane GAP = 12） */
    private static final float LANE_GAP_PX = 12f;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);

    private List<Item> items = Collections.emptyList();
    private Player player;
    private ControllerProbe controllerProbe;
    private boolean enabled = true;

    private final List<Active> active = new ArrayList<>();
    private long lastPosMs = -1;

    private float textSize = 22f;
    private float laneH = 32f;
    private int lanes = 8;
    /** 网页设置项（可被 meta / setOptions 覆盖） */
    private float opacity = 0.9f;
    private float scale = 1f;
    private long scrollMs = 12_000L;
    private float areaRatio = 0.7f;
    /** 预设档位开启矮屏补偿；custom 档关闭（与网页 autoFit 同口径） */
    private boolean autoFit = true;
    private int fillAlpha = 230;
    private int outlineAlpha = 195;
    /** 验收/排障计数（只在 debug 打开时展示，不参与渲染决策） */
    private long spawnedCount = 0, removedCount = 0;
    private boolean debugDraw = false;
    private final Paint debugPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static final class Active {
        final Item item;
        float w;
        int lane;
        final float top;
        /** 弹幕进入的播放器时间（滚动弹幕按自身时间定位，静态按此过期） */
        final long bornAt;
        /** 实际滚动时长（长弹幕按网页 durFor 加速） */
        final long durMs;

        Active(Item item, int lane, float top, long bornAt, long durMs, float w) {
            this.item = item;
            this.lane = lane;
            this.top = top;
            this.bornAt = bornAt;
            this.durMs = durMs;
            this.w = w;
        }
    }

    public DanmakuOverlay(Context context) {
        super(context);
        init();
    }

    /** XML 里 <com.meow.tv.DanmakuOverlay> 必须走这个构造器，否则 inflate 直接崩。 */
    public DanmakuOverlay(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public DanmakuOverlay(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setWillNotDraw(false);
        debugPaint.setColor(Color.RED);
        debugPaint.setStyle(Paint.Style.FILL);
        setClickable(false);
        setFocusable(false);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(3f);
        outline.setColor(Color.BLACK);
        fill.setColor(Color.WHITE);
        fill.setTextAlign(Paint.Align.LEFT);
        outline.setTextAlign(Paint.Align.LEFT);
    }

    public void bind(Player p, ControllerProbe probe) {
        player = p;
        controllerProbe = probe;
    }

    /**
     * 套用网页的弹幕设置（透明度/字号/速度/区域）。
     *
     * <p>不传就保持默认（0.9 / 1x / 12s / 70%），与网页默认一致；
     * 老网页没有这些字段时不会把原生端调歪。
     */
    public void setOptions(float opacity, float scale, int durationSec, float areaRatio) {
        setOptions(opacity, scale, durationSec, areaRatio, true);
    }

    /** 含 autoFit 的完整设置（网页 meta/dm.autoFit；旧调用方走 4 参默认 true）。 */
    public void setOptions(float opacity, float scale, int durationSec, float areaRatio, boolean autoFit) {
        this.opacity = Math.max(0.2f, Math.min(1f, opacity));
        this.scale = Math.max(0.5f, Math.min(2f, scale));
        this.scrollMs = Math.max(4, Math.min(30, durationSec)) * 1000L;
        this.areaRatio = Math.max(0.3f, Math.min(1f, areaRatio));
        this.autoFit = autoFit;
        active.clear();
        recomputeMetrics();
        postInvalidateOnAnimation();
    }

    public void setItems(List<Item> list) {
        items = list == null ? Collections.<Item>emptyList() : list;
        active.clear();
        lastPosMs = -1;
        postInvalidateOnAnimation();
    }

    public void setEnabled(boolean on) {
        enabled = on;
        if (!on) active.clear();
        postInvalidateOnAnimation();
    }

    public boolean hasItems() {
        return !items.isEmpty();
    }

    /** 验收/排障：已解析条数。 */
    public int itemCount() { return items.size(); }

    /** 验收/排障：当前在场条数。 */
    public int activeCount() { return active.size(); }

    /** 验收/排障：打开后画一个固定红块 + 计数，用来区分"没画"和"画到屏外"。 */
    public void setDebugDraw(boolean on) { debugDraw = on; postInvalidateOnAnimation(); }

    public String debugStats() {
        return "items=" + items.size() + " active=" + active.size()
                + " spawned=" + spawnedCount + " removed=" + removedCount
                + " lanes=" + lanes + " text=" + (int) textSize
                + " area=" + effectiveArea() + " op=" + effectiveOpacity()
                + " fit=" + (autoFit ? 1 : 0);
    }

    /** 结构化诊断（写入原生弹幕诊断存储，供 Web 播放信息面板读取）。 */
    public org.json.JSONObject debugStatsJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("items", items.size());
            o.put("active", active.size());
            o.put("spawned", spawnedCount);
            o.put("removed", removedCount);
            o.put("lanes", lanes);
            o.put("text", (int) textSize);
            o.put("area", effectiveArea());
            o.put("opacity", effectiveOpacity());
            o.put("autoFit", autoFit);
        } catch (Throwable ignored) {
        }
        return o;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        recomputeMetrics();
    }

    /** 与网页 DanmakuRenderer.fitBoost 同公式：容器高度 <540 时抬显示区域。 */
    private float fitBoost() {
        if (!autoFit) return 0f;
        float h = getHeight();
        if (h <= 1f || h >= 540f) return 0f;
        return Math.min(0.15f, ((540f - h) / 540f) * 0.28f);
    }

    /** 实际显示区域：预设档位下按矮屏补偿；custom 不补偿。 */
    private float effectiveArea() {
        float base = Math.max(0.3f, Math.min(1f, areaRatio));
        return Math.min(1f, Math.round((base + fitBoost()) * 100f) / 100f);
    }

    /** 实际透明度：矮屏略微提高可读性，上限 1；大屏保持用户原值。 */
    private float effectiveOpacity() {
        float base = Math.max(0.2f, Math.min(1f, opacity));
        float boost = autoFit ? Math.min(0.12f, fitBoost() * 0.8f) : 0f;
        return Math.min(1f, Math.round((base + boost) * 100f) / 100f);
    }

    private float spriteH() {
        return (float) Math.ceil(textSize) + SPRITE_PAD_Y * 2f;
    }

    /**
     * 字号/车道/区域全部按网页 DanmakuRenderer 重算。
     *
     * <p>字号：22 * scale * 窄屏补偿 * 矮屏补偿（12~40）；
     * 行高：ceil(字号) + 8px 留白 + 2；车道数：floor(H * effectiveArea / 行高)，至少 3；
     * 顶部/底部静态弹幕不再预留固定行，而是与滚动弹幕共用车道并按纵向区间避让。
     */
    private void recomputeMetrics() {
        int w = getWidth();
        int h = getHeight();
        if (h <= 0) return;
        float base = 22f * scale;
        float narrow = w >= 640 ? 1f : Math.max(0.62f, w / 640f);
        float shortFactor = Math.min(1f, Math.max(0.66f, h / 480f));
        textSize = Math.max(12f, Math.min(40f, base * narrow * shortFactor));
        laneH = (float) Math.ceil(textSize) + SPRITE_PAD_Y * 2f + 2f;
        lanes = Math.max(3, (int) Math.floor((h * effectiveArea()) / laneH));
        fill.setTextSize(textSize);
        outline.setTextSize(textSize);
        float effOp = effectiveOpacity();
        fillAlpha = Math.max(0, Math.min(255, Math.round(effOp * 255f)));
        outlineAlpha = Math.max(0, Math.min(255, Math.round(Math.min(1f, effOp * 0.85f) * 255f)));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!enabled || items.isEmpty() || player == null) return;
        if (controllerProbe != null && controllerProbe.visible()) {
            postInvalidateOnAnimation();
            return;
        }

        long pos = player.getCurrentPosition();
        if (lastPosMs < 0 || Math.abs(pos - lastPosMs) > 2_500L) {
            active.clear();
        }
        lastPosMs = pos;

        spawn(pos);
        drawActive(canvas, pos);

        if (debugDraw) {
            // 固定参考块：能看到它 = Canvas 通路正常，问题在弹幕坐标/透明度
            canvas.drawRect(getWidth() - 90f, 30f, getWidth() - 40f, 80f, debugPaint);
            debugPaint.setTextSize(22f);
            debugPaint.setColor(Color.RED);
            canvas.drawText("SPAWN=" + spawnedCount, getWidth() - 300f, 120f, debugPaint);
        }

        /*
         * 续帧契约（2026-11-20 投影仪实测两次踩坑）：
         * 起播时 onDraw 先跑在缓冲阶段，player.isPlaying() 还是 false。
         * 只在 true 时续帧，链条会断在第一次缓冲上——之后再没人 invalidate，
         * spawned 永远停在 0/1，屏幕上一根弹幕都没有（数据与设置其实都对）。
         * 播放中 60fps；非播放态用 300ms 惰性帧兜住"开播/切集/让路恢复"，
         * 也不至于暂停时白转 60fps。
         */
        if (player.isPlaying()) postInvalidateOnAnimation();
        else postInvalidateDelayed(300);
    }

    /** 把 [pos-1.2s, pos] 内还没上场的弹幕放进活跃表 */
    private void spawn(long pos) {
        int i = lowerBound(pos - SPAWN_WINDOW_MS);
        for (; i < items.size(); i++) {
            Item it = items.get(i);
            if (it.timeMs > pos) break;
            if (it.timeMs < pos - SPAWN_WINDOW_MS) continue;
            if (contains(it)) continue;
            if (active.size() >= MAX_ACTIVE) continue;
            float width = Math.max(24f, (float) Math.ceil(fill.measureText(it.text)) + SPRITE_PAD_X * 2f);
            if (it.mode == 4 || it.mode == 5) {
                boolean isTop = it.mode == 5;
                int lane = findStaticLane(isTop);
                if (lane < 0) continue; // 静态位已满：丢弃，不叠字
                float top = staticTopOf(isTop, lane);
                // 静态弹幕优先：同纵向区间的滚动弹幕让位
                evictScrollingAt(top);
                active.add(new Active(it, lane, top, pos, scrollMs, width));
                spawnedCount++;
            } else {
                long durMs = durFor(width, getWidth(), scrollMs);
                long born = Math.min(it.timeMs, pos);
                int lane = pickLane(width, durMs, born, pos);
                if (lane < 0) continue; // 所有轨道都占着：丢弃，不叠到别人身上
                float top = lane * laneH + SPRITE_PAD_Y;
                active.add(new Active(it, lane, top, born, durMs, width));
                spawnedCount++;
            }
        }
    }

    private boolean contains(Item it) {
        for (int i = 0; i < active.size(); i++) {
            if (active.get(i).item == it) return true;
        }
        return false;
    }

    /**
     * 长弹幕加速（网页 DanmakuRenderer.durFor）：宽度超过屏宽 20% 时按时长
     * 比例缩短，下限 30% 且不超过 1.6 倍基准线速度；短弹幕保持基准时长。
     */
    private static long durFor(float width, float viewWidth, long baseMs) {
        float refW = viewWidth * 0.2f;
        if (width <= refW) return baseMs;
        float factor = Math.max(0.3f, refW / width);
        long byFactor = (long) Math.max(2_000f, baseMs * factor);
        if (byFactor >= baseMs) return byFactor;
        float vBase = (viewWidth + refW) / (baseMs / 1000f); // px/s
        float maxSpeed = vBase * 1.6f;
        float minDurMs = (viewWidth + width) / maxSpeed * 1000f;
        return (long) Math.max(2_000f, Math.max((float) byFactor, minDurMs));
    }

    private float staticTopOf(boolean isTop, int lane) {
        if (isTop) return lane * laneH + SPRITE_PAD_Y;
        return getHeight() - 14f - (float) Math.ceil(textSize) - lane * laneH;
    }

    /** 给定 top 的纵向区间是否已与 active 中弹幕重叠（staticOnly 只查静态弹幕）。 */
    private boolean occupies(float top, boolean staticOnly) {
        float h = spriteH();
        for (int i = 0; i < active.size(); i++) {
            Active a = active.get(i);
            boolean stat = a.item.mode == 4 || a.item.mode == 5;
            if (staticOnly && !stat) continue;
            if (top < a.top + h && a.top < top + h) return true;
        }
        return false;
    }

    /** 顶/底静态弹幕共享占用判断，从最靠边的一侧向内找空位；找不到返回 -1。 */
    private int findStaticLane(boolean isTop) {
        for (int lane = 0; lane < lanes; lane++) {
            if (!occupies(staticTopOf(isTop, lane), true)) return lane;
        }
        return -1;
    }

    /** 静态弹幕占位后，清掉同一纵向区间内的滚动弹幕。 */
    private void evictScrollingAt(float top) {
        float h = spriteH();
        Iterator<Active> it = active.iterator();
        while (it.hasNext()) {
            Active a = it.next();
            if (a.item.mode == 4 || a.item.mode == 5) continue;
            if (top < a.top + h && a.top < top + h) it.remove();
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /**
     * 与网页 DanmakuRenderer.pickLane 同口径找轨道：
     * 跳过被静态弹幕占据的纵向区间，按滚动弹幕当前横向位置 + 入场窗口 + 追尾判定
     * 判断冲突；全部占满返回 -1（宁可少，不叠字）。
     */
    private int pickLane(float width, long durMs, long born, long pos) {
        float w = getWidth();
        float pNew = clamp((pos - born) / (float) durMs, 0f, 1.6f);
        float x0 = w - pNew * (w + width);
        float newLeft = x0 - width - LANE_GAP_PX;
        for (int lane = 0; lane < lanes; lane++) {
            float laneTop = lane * laneH + SPRITE_PAD_Y;
            if (occupies(laneTop, true)) continue;
            boolean blocked = false;
            for (int i = 0; i < active.size(); i++) {
                Active a = active.get(i);
                if (a.item.mode == 4 || a.item.mode == 5) continue;
                if (a.lane != lane) continue;
                float p = clamp((pos - a.bornAt) / (float) a.durMs, 0f, 1.6f);
                float left = w - p * (w + a.w);
                float right = left + a.w;
                if (left <= w && right > newLeft) {
                    blocked = true;
                    break;
                }
                if (durMs < a.durMs) {
                    float vNew = (w + width) / (float) durMs; // px/ms
                    float vOld = (w + a.w) / (float) a.durMs;
                    if (vNew > vOld) {
                        float gapNow = right - newLeft;
                        float catchUp = gapNow > 0 ? gapNow / (vNew - vOld) : 0f;
                        float oldRemain = (1f - p) * a.durMs;
                        if (catchUp < oldRemain) {
                            blocked = true;
                            break;
                        }
                    }
                }
            }
            if (!blocked) return lane;
        }
        return -1;
    }

    private void drawActive(Canvas canvas, long pos) {
        float w = getWidth();
        Paint.FontMetrics fm = fill.getFontMetrics();
        Iterator<Active> iter = active.iterator();
        while (iter.hasNext()) {
            Active a = iter.next();
            Item it = a.item;
            boolean stat = it.mode == 4 || it.mode == 5;
            float x;
            if (stat) {
                if (pos - a.bornAt > STATIC_MS) {
                    removedCount++;
                    iter.remove();
                    continue;
                }
                x = (w - a.w) / 2f;
            } else {
                float p = clamp((pos - a.bornAt) / (float) a.durMs, 0f, 1.6f);
                x = w - p * (w + a.w);
                if (x + a.w < 0) {
                    removedCount++;
                    iter.remove();
                    continue;
                }
            }
            float baseline = a.top - fm.ascent;
            int save = canvas.save();
            canvas.clipRect(0, 0, w, getHeight());
            fill.setColor(it.color);
            fill.setAlpha(fillAlpha);
            outline.setColor(Color.BLACK);
            outline.setAlpha(outlineAlpha);
            canvas.drawText(it.text, x, baseline, outline);
            canvas.drawText(it.text, x, baseline, fill);
            canvas.restoreToCount(save);
        }
    }

    private int lowerBound(long timeMs) {
        int lo = 0;
        int hi = items.size() - 1;
        int ans = items.size();
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (items.get(mid).timeMs >= timeMs) {
                ans = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return ans;
    }
}