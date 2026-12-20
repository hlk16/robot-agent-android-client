package com.lhht.xiaozhi.views;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.View;

import java.util.Locale;

/**
 * 蔚来 NOMI 风格的描边表情眼睛。
 *
 * <p>纯黑底上没有眼白、没有瞳孔，只有两条白色圆头描边弧线 ——
 * 和 NOMI 一样，所有情绪都靠"眼睛这条线怎么弯"来表达。
 *
 * <p><b>眼型怎么画</b>：每只眼是一条椭圆弧（{@code Path.addArc}），
 * 用描边 + 圆头线帽画成粗细均匀的白线，而不是实心色块。
 * 弧的参数只有两个：
 * <ul>
 *   <li>{@code arcSpan}（张角）：180° 是参考图里向上拱起的笑眼（∩）；
 *       215° 左右是睁开的眼睛；360° 是惊讶的圆眼（O）；</li>
 *   <li>{@code heightScale}（拱高）：压扁到接近 0 就是闭眼/眨眼的一条横线。</li>
 * </ul>
 *
 * <p>这两个参数以及宽高缩放、倾斜、位移都是连续量，所以情绪之间可以平滑插值，
 * 眨眼也只是把拱高平滑压到 0 再弹回来，不需要切换图元。
 *
 * <p>动画用 {@link Choreographer} 逐帧驱动，而不是堆一堆 ValueAnimator：
 * 注视点、眼睑开合、情绪插值这些状态是连续演进的，用并行的动画器很难协调，
 * 而且每帧要跑多个 evaluator。
 */
public class EyeView extends View {

    // ================================================================
    //  眼睛形态
    // ================================================================

    /**
     * 情绪状态。由服务端消息里的 {@code emotion} 字段驱动。
     *
     * <p><b>枚举名与服务端取值刻意保持同名</b>，因此 {@link #emotionOfName} 可以直接
     * {@code valueOf}，不需要再维护第二张映射表 —— 两张表对不上是这类映射最容易出的问题。
     * 括号里是服务端那张表给的参考 emoji，纯注释用途。
     */
    public enum Emotion {
        NEUTRAL,      // 😶 中性 / 无表情
        HAPPY,        // 🙂 微笑（服务端默认值）
        LAUGHING,     // 😆 大笑
        FUNNY,        // 😂 笑 cry
        LOVING,       // 😍 喜爱
        KISSY,        // 😘 亲亲
        CONFIDENT,    // 😏 得意
        COOL,         // 😎 酷
        WINKING,      // 😉 眨眼
        SILLY,        // 😜 调皮
        SAD,          // 😔 失落
        ANGRY,        // 😠 生气
        CRYING,       // 😭 大哭
        SURPRISED,    // 😲 惊讶
        SHOCKED,      // 😱 震惊
        EMBARRASSED,  // 😳 害羞
        THINKING,     // 🤔 思考
        CONFUSED,     // 🙄 无语 / 翻白眼
        RELAXED,      // 😌 放松
        SLEEPY,       // 😴 困
        DELICIOUS     // 🤤 馋 / 流口水
    }

    private static final String TAG = "EyeView";

    // ---- 尺寸：全部按视图大小的比例算，换布局尺寸不用改代码 ----
    //
    // 视图必须比"眼睛本身占的范围"大出一圈，否则视线跟随会把眼睛移动出画布边界，
    // 被 View 自身的 Canvas 裁掉（View 画不出自己的 bounds）。
    private static final float EYE_WIDTH_RATIO = 0.225f;  // 单只眼宽 / 视图宽 ≈ 67dp
    private static final float EYE_HEIGHT_RATIO = 0.48f;  // 单只眼高 / 视图高 ≈ 82dp
    /**
     * 两只眼中心距 / 单眼宽。
     * NOMI 的眼距偏宽才显呆萌；之前实心胶囊用 2.4 太散，描边弧线用 1.9 刚好。
     */
    private static final float EYE_GAP_RATIO = 1.9f;

    /** 描边线宽 / 单眼宽。参考图里线宽约是弧宽的 13%，圆头收尾。 */
    private static final float STROKE_WIDTH_RATIO = 0.13f;

    // ---- 弧线参数（角度/比例）----
    /** NOMI 待机睁眼：整圈竖直椭圆描边，像两个「0 0」。 */
    private static final float SPAN_OVAL = 360f;
    /** 笑眼 ∩：正好半椭圆，和参考图一致。 */
    private static final float SPAN_SMILE = 180f;
    /** 待机眼睛的宽度比例：窄一点、高一点，才像 NOMI 的竖椭圆。 */
    private static final float NEUTRAL_WIDTH_SCALE = 0.74f;

    // ---- 待机自发小动作（idle director）----
    // 参考 NOMI / 机器人眼睛动效的通用做法：待机不是完全静止，而是每隔几秒
    // 自发做一次短促的小动作（扫视、偷笑、好奇、双眨眼），动作之间留随机间隔。
    private static final long IDLE_MIN_GAP_MS = 2200L;
    private static final long IDLE_MAX_GAP_MS = 5200L;
    /** 情绪切回中性后先安静这么久，避免刚说完话立刻乱动。 */
    private static final long IDLE_SETTLE_MS = 1200L;
    /** 连眨两下时第二下的间隔。 */
    private static final long IDLE_DOUBLE_BLINK_GAP_MS = 170L;
    private static final float IDLE_GAZE_TAU_MS = 85f;

    private static final int IDLE_NONE = 0;
    private static final int IDLE_LOOK_LEFT = 1;
    private static final int IDLE_LOOK_RIGHT = 2;
    private static final int IDLE_LOOK_UP = 3;
    private static final int IDLE_SMILE = 4;
    private static final int IDLE_CURIOUS = 5;
    private static final int IDLE_WINK = 6;
    private static final int IDLE_DOUBLE_BLINK = 7;
    private static final int IDLE_TWINKLE = 8;
    private static final int IDLE_STRETCH = 9;

    // ================================================================
    //  动画节奏
    // ================================================================

    /** 一次眨眼的完整时长（闭合 + 睁开）。真人约 100～150ms。 */
    private static final long BLINK_DURATION_MS = 140;
    /** 两次眨眼的间隔随机区间。真人平均 3～5 秒一次，不要做成机械定时。 */
    private static final long BLINK_MIN_GAP_MS = 2600;
    private static final long BLINK_MAX_GAP_MS = 5200;
    /** 闭眼闭合段占整个眨眼的比例。小于 0.5 即"落下快、抬起慢"。 */
    private static final float BLINK_CLOSE_RATIO = 0.4f;

    /** 呼吸周期。慢到几乎察觉不到，但能让眼睛不"死"在屏幕上。 */
    private static final long BREATH_PERIOD_MS = 4200;
    private static final float BREATH_AMPLITUDE = 0.025f;  // 尺寸浮动 ±2.5%

    /**
     * 情绪过渡的时间常数（毫秒）。
     * 约 3 倍时间常数后基本到位，即 270ms 左右完成一次表情切换 ——
     * 比眨眼慢、比"慢慢变"快，接近真人换表情的速度。
     */
    private static final float EMOTION_TAU_MS = 90f;

    /** 说话时眼睛随音量的轻微膨胀比例。 */
    private static final float SPEECH_SCALE = 0.03f;
    /** 说话时线宽略微变粗，像屏息/发光更亮一点。 */
    private static final float SPEECH_STROKE_BOOST = 0.12f;
    /** 音量平滑时间常数。 */
    private static final float SPEECH_TAU_MS = 70f;
    /** 超过这么久没收到音量更新就认为没在说话，自动回落。 */
    private static final long SPEECH_TIMEOUT_MS = 350L;

    // ---- 默认尺寸（wrap_content 时用）----
    private static final float DEFAULT_WIDTH_DP = 280f;
    private static final float DEFAULT_HEIGHT_DP = 160f;

    private final Paint eyePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 小装饰（话筒、爱心、泪滴、Zzz 等）用的细一档描边。 */
    private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 复用，绝不在 onDraw 里 new —— 每帧重建 Path 会把主线程拖垮。 */
    private final Path eyePath = new Path();
    private final Path accentPath = new Path();
    private final RectF arcRect = new RectF();

    // ---- 当前形态（逐帧向目标插值）----
    private final Expression leftExpr = new Expression();
    private final Expression rightExpr = new Expression();
    // ---- 目标形态（由情绪决定，切换情绪时整体换掉）----
    private final Expression targetLeft = new Expression();
    private final Expression targetRight = new Expression();

    private Emotion emotion = Emotion.NEUTRAL;

    /** 眨眼带来的额外开合：[0,1]，1 = 没在眨。会把弧线拱高压扁，0 时成一条横线。 */
    private float blinkLid = 1f;
    /** 本次眨眼的起始时刻，负值表示当前没在眨。 */
    private long blinkStartedAt = -1L;
    /** 下一次该眨眼的时刻。 */
    private long nextBlinkAt;
    /** 呼吸相位，[0,1)。 */
    private float breathPhase;

    /** 说话音量目标值 [0,1]，由外部音频回调写入。 */
    private float targetVoiceLevel;
    /** 平滑后的音量，绘制用。 */
    private float voiceLevel;
    /** 最近一次收到音量更新的时刻（单调时钟），用于自动回落。 */
    private long lastVoiceUpdateAt = -1L;

    /** 当前情绪已经持续了多久（毫秒），用于大笑弹动等二级动作。 */
    private long emotionAgeMs;
    /** 最近一次设置情绪的时刻，用来判断待机是否已经安静下来。 */
    private long emotionSetAt;

    // ---- 待机自发动作状态 ----
    private long nextIdleAt;
    private int idleAction = IDLE_NONE;
    private long idleStartedAt;
    private long idleDurationMs;
    /** 待机动作附加的视线偏移（叠加在人脸追踪的视线上），[-1,1]。 */
    private float idleGazeTargetX;
    private float idleGazeTargetY;
    private float idleGazeX;
    private float idleGazeY;
    /** 双眨眼第二下的时刻，负值表示没有排期。 */
    private long secondBlinkAt = -1L;

    // ---- 视线跟随 ----
    /** 目标视线，用户视角 [-1,1]，由人脸追踪写入。 */
    private float targetGazeX;
    private float targetGazeY;
    /** 平滑后的实际视线，绘制用。 */
    private float gazeX;
    private float gazeY;
    /** 最近一次检测到人脸的时刻，用于丢失容忍。 */
    private long lastFaceSeenAt = -1L;

    /** 连续这么久检测不到人脸，才让视线缓慢回中。 */
    private static final long FACE_LOST_GRACE_MS = 600;
    /**
     * 视线的最大位移，相对单眼宽/高。
     *
     * <p>原来 0.80 相对眼宽，最大位移接近一整只眼，看起来像两张贴纸在屏幕上滑。
     * 压低到 0.45 / 0.16 后，眼神跟手但仍然像"眼珠在眼窝里转"。
     * 人脸一般在画面中间，nx 通常只有 ±0.3，所以先在
     * {@link #setGazeTarget} 里乘增益，再在这里乘位移范围。
     */
    private static final float GAZE_X_RANGE = 0.45f;
    private static final float GAZE_Y_RANGE = 0.16f;

    /**
     * 呈现层的夸张系数。
     *
     * <p>追踪器输出的 nx/ny 是"人脸在画面里的真实相对位置"，相机视野比人眼窄，
     * 人稍微偏头就出画了，所以原始值天然偏小。这里放大到 1.6 / 1.3 倍后再饱和，
     * 小幅度移动也能看出眼睛在跟。
     */
    private static final float GAZE_X_GAIN = 1.9f;
    private static final float GAZE_Y_GAIN = 1.5f;

    /**
     * 视线平滑的时间常数，比情绪（90ms）短得多。
     *
     * <p>情绪是"慢慢化过去"才自然；视线是跟手动作，拖久了就是延迟。
     * 用 45ms：约 135ms 到位，跟得上头部移动，同时仍能吃掉检测器的帧间抖动。
     */
    private static final float GAZE_TAU_MS = 45f;

    private long lastFrameMs;

    private boolean running;

    /**
     * 一只眼睛的形态参数。
     *
     * <p>全部是连续量，换布局尺寸不用改任何数字。
     */
    private static final class Expression {
        /** 椭圆弧张角（度）：180 = ∩ 笑眼，360 = 竖椭圆待机眼。 */
        float arcSpan = SPAN_OVAL;
        /** 整只眼的宽度缩放。 */
        float widthScale = NEUTRAL_WIDTH_SCALE;
        /** 弧拱高度缩放；眨眼时再乘 blinkLid，压到 0 就成一条横线。 */
        float heightScale = 1f;
        /** 倾斜角度（度）：正值 = 左端低、右端高。 */
        float tilt = 0f;
        /** 整体上下偏移（相对眼高），正值向下。 */
        float offsetY = 0f;

        void copyFrom(Expression o) {
            arcSpan = o.arcSpan;
            widthScale = o.widthScale;
            heightScale = o.heightScale;
            tilt = o.tilt;
            offsetY = o.offsetY;
        }
    }

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            step(frameTimeNanos / 1_000_000L);
            invalidate();
            if (running) {
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    public EyeView(Context context) {
        super(context);
        init();
    }

    public EyeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public EyeView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        eyePaint.setColor(Color.WHITE);
        eyePaint.setStyle(Paint.Style.STROKE);
        eyePaint.setStrokeCap(Paint.Cap.ROUND);
        eyePaint.setStrokeJoin(Paint.Join.ROUND);

        accentPaint.setColor(Color.WHITE);
        accentPaint.setStyle(Paint.Style.STROKE);
        accentPaint.setStrokeCap(Paint.Cap.ROUND);
        accentPaint.setStrokeJoin(Paint.Join.ROUND);

        setEmotionInternal(Emotion.NEUTRAL);
        nextIdleAt = nowMs() + IDLE_SETTLE_MS + randomIdleGap();
        // 初始就位，避免进场时从"零形态"展开
        leftExpr.copyFrom(targetLeft);
        rightExpr.copyFrom(targetRight);

        scheduleNextBlink(nowMs());
    }

    /**
     * 单调时钟，单位毫秒。
     *
     * <p>⚠️ 必须和 {@link Choreographer.FrameCallback#doFrame} 给的 frameTimeNanos 同源 ——
     * 后者基于 {@code System.nanoTime()}，不是墙上时间。混用 {@code System.currentTimeMillis()}
     * 的话两者差了近半个世纪，比较结果恒为 false，眼睛会一次都不眨。
     */
    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private float dp(float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    // ================================================================
    //  对外接口
    // ================================================================

    /** 切换情绪。内部会平滑过渡，不是瞬间跳变。可在任意线程调用。 */
    public void setEmotion(Emotion emotion) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post(() -> setEmotion(emotion));
            return;
        }
        setEmotionInternal(emotion == null ? Emotion.NEUTRAL : emotion);
    }

    /**
     * 用服务端的 {@code emotion} 字段名切换情绪（如 "happy" / "laughing"）。
     *
     * <p>优先用这个，而不是从正文里猜 emoji —— 服务端已经给出明确答案了。
     */
    public void setEmotionByName(String name) {
        setEmotion(emotionOfName(name));
    }

    /** 服务端取值 → 枚举。认不出来一律回落 {@link Emotion#NEUTRAL}，不崩也不卡住。 */
    private static Emotion emotionOfName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return Emotion.NEUTRAL;
        }
        try {
            return Emotion.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "未知的 emotion 值，回落 NEUTRAL: " + name);
            return Emotion.NEUTRAL;
        }
    }

    /**
     * 按 emoji 切换情绪。
     *
     * <p>只作为兜底：服务端没给 {@code emotion} 字段时才用。
     * 从正文里猜 emoji 本来就是不可靠的 —— LLM 不吐 emoji 就完全没表情，
     * 而且同一个 emoji 在不同语境下未必是同一种情绪。
     *
     * <p>emoji 串里可能有多个表情，取<b>第一个能识别</b>的。
     *
     * <p>⚠️ <b>没有可识别的表情时什么都不做</b>（不是回落 NEUTRAL）。
     * "没解析到表情"和"情绪是中性"是两回事：如果这里回落 NEUTRAL，
     * 调用方一个疏忽就会把服务端刚下发的情绪抹掉 —— 想主动复位请显式调
     * {@link #setEmotion(Emotion)} 传 {@link Emotion#NEUTRAL}。
     */
    public void setEmotionByEmoji(String emoji) {
        Emotion e = emotionOf(emoji);
        if (e != null) {
            setEmotion(e);
        }
    }

    public Emotion getEmotion() {
        return emotion;
    }

    /**
     * 设置视线目标（人脸追踪调用）。
     *
     * <p>没有瞳孔，所以"看向某处"就是两只眼睛整体朝那个方向偏移一点。
     *
     * @param nx    归一化 X，[-1,1]，<b>已经是用户视角</b>（镜像由检测端处理）
     * @param ny    归一化 Y，[-1,1]，正值向下
     * @param found 本帧是否检测到人脸。传 false 时<b>不会立刻回中</b>，
     *              而是等 {@link #FACE_LOST_GRACE_MS} 之后才缓慢归位 ——
     *              级联分类器偶尔漏一两帧是常态，瞬间回中会让眼睛一惊一乍。
     */
    public void setGazeTarget(float nx, float ny, boolean found) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post(() -> setGazeTarget(nx, ny, found));
            return;
        }
        if (!found) return;      // 丢失交给 step() 里的宽限期处理

        // 放大到画面边缘时饱和：轻微偏头就有明显反馈，偏得多也不会飞出视图
        targetGazeX = clamp(nx * GAZE_X_GAIN, -1f, 1f);
        targetGazeY = clamp(ny * GAZE_Y_GAIN, -1f, 1f);
        lastFaceSeenAt = nowMs();
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * 设置 AI 说话音量 [0,1]，驱动眼睛随语音轻微膨胀、线宽变粗。
     *
     * <p>由音频解码/播放回调传入即可，不需要调用方节流；内部会平滑，
     * 并且超过 {@link #SPEECH_TIMEOUT_MS} 没更新会自动回落到 0。
     * 可在任意线程调用。
     */
    public void setVoiceLevel(float level) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post(() -> setVoiceLevel(level));
            return;
        }
        targetVoiceLevel = clamp(level, 0f, 1f);
        lastVoiceUpdateAt = nowMs();
    }

    private void setEmotionInternal(Emotion emotion) {
        long now = nowMs();
        if (idleAction != IDLE_NONE) {
            cancelIdleAction();
        }
        boolean changed = this.emotion != emotion;
        this.emotion = emotion;
        applyEmotion(emotion, targetLeft, true);
        applyEmotion(emotion, targetRight, false);
        emotionSetAt = now;
        if (emotion == Emotion.NEUTRAL) {
            nextIdleAt = now + IDLE_SETTLE_MS + randomIdleGap();
        }
        if (changed) {
            emotionAgeMs = 0L;
            // 换表情时顺手眨一下，像"反应过来"，也比眼型直接干变自然
            if (running && blinkStartedAt < 0L) {
                blinkStartedAt = now;
            }
        }
    }

    // ================================================================
    //  emoji → 情绪映射表
    // ================================================================

    /**
     * 把 emoji 串映射成情绪。
     *
     * <p>按码点遍历而不是用 contains —— 一个 emoji 往往由两个 char 组成
     * （代理对），直接匹配字符串既慢又容易漏。
     */
    private static Emotion emotionOf(String emoji) {
        if (emoji == null || emoji.isEmpty()) {
            return null;
        }
        for (int i = 0; i < emoji.length(); ) {
            int cp = emoji.codePointAt(i);
            Emotion e = emotionOfCodePoint(cp);
            if (e != null) {
                return e;
            }
            i += Character.charCount(cp);
        }
        return null;
    }

    private static Emotion emotionOfCodePoint(int cp) {
        switch (cp) {
            // ---- 微笑 ----
            case 0x1F600: // 😀
            case 0x1F603: // 😃
            case 0x1F604: // 😄
            case 0x1F60A: // 😊
            case 0x1F917: // 🤗
            case 0x1F63A: // 😺
            case 0x263A:  // ☺
                return Emotion.HAPPY;

            // ---- 大笑 ----
            case 0x1F601: // 😁
            case 0x1F606: // 😆
                return Emotion.LAUGHING;

            // ---- 笑到飙泪 ----
            case 0x1F602: // 😂
            case 0x1F923: // 🤣
                return Emotion.FUNNY;

            // ---- 喜爱 ----
            case 0x1F60D: // 😍
            case 0x1F929: // 🤩
            case 0x1F970: // 🥰
            case 0x2764:  // ❤
                return Emotion.LOVING;

            case 0x1F618: // 😘
            case 0x1F617: // 😗
                return Emotion.KISSY;

            case 0x1F60F: // 😏
                return Emotion.CONFIDENT;

            case 0x1F60E: // 😎
                return Emotion.COOL;

            case 0x1F609: // 😉
                return Emotion.WINKING;

            case 0x1F61C: // 😜
            case 0x1F61B: // 😛
            case 0x1F61D: // 😝
                return Emotion.SILLY;

            // ---- 失落 ----
            case 0x1F614: // 😔
            case 0x1F61E: // 😞
            case 0x1F622: // 😢
            case 0x1F641: // 🙁
            case 0x1F63F: // 😿
            case 0x1F494: // 💔
            case 0x2639:  // ☹
                return Emotion.SAD;

            case 0x1F62D: // 😭
                return Emotion.CRYING;

            // ---- 生气 ----
            case 0x1F620: // 😠
            case 0x1F621: // 😡
            case 0x1F624: // 😤
            case 0x1F92C: // 🤬
                return Emotion.ANGRY;

            // ---- 惊讶 ----
            case 0x1F62E: // 😮
            case 0x1F62F: // 😯
            case 0x203C:  // ‼
            case 0x2049:  // ⁉
            case 0x2757:  // ❗
            case 0x2753:  // ❓
                return Emotion.SURPRISED;

            // ---- 震惊 ----
            case 0x1F631: // 😱
            case 0x1F632: // 😲
            case 0x1F635: // 😵
                return Emotion.SHOCKED;

            case 0x1F633: // 😳
            case 0x1F605: // 😅
                return Emotion.EMBARRASSED;

            // ---- 思考 ----
            case 0x1F914: // 🤔
            case 0x1F928: // 🤨
            case 0x1F9D0: // 🧐
                return Emotion.THINKING;

            case 0x1F644: // 🙄
                return Emotion.CONFUSED;

            case 0x1F60C: // 😌
                return Emotion.RELAXED;

            // ---- 困 ----
            case 0x1F4A4: // 💤
            case 0x1F62A: // 😪
            case 0x1F634: // 😴
            case 0x1F971: // 🥱
                return Emotion.SLEEPY;

            // ---- 馋 ----
            case 0x1F924: // 🤤
            case 0x1F60B: // 😋
                return Emotion.DELICIOUS;

            default:
                return null;
        }
    }

    // ================================================================
    //  情绪 → 眼型
    // ================================================================

    /**
     * 把情绪翻译成一只眼睛的形态参数。
     *
     * @param isLeftEye 左右眼的 tilt 方向相反（"外眼角"在哪边不一样），
     *                  所以必须分开算，不能一套参数两只眼共用。
     */
    private static void applyEmotion(Emotion emotion, Expression out, boolean isLeftEye) {
        // 先复位成待机形态（竖直椭圆描边 0 0），再按情绪改
        out.arcSpan = SPAN_OVAL;
        out.widthScale = NEUTRAL_WIDTH_SCALE;
        out.heightScale = 1f;
        out.tilt = 0f;
        out.offsetY = 0f;

        // 左右眼的倾斜方向相反（"外眼角"在哪边不一样）。
        // tilt 正值 = 左端低右端高，所以下面统一用这两个符号，
        // 免得每行都写一遍 isLeftEye ? a : -a。
        final float droop = isLeftEye ? 1f : -1f;   // 外眼角下垂
        final float raise = isLeftEye ? -1f : 1f;   // 外眼角上挑

        switch (emotion) {
            // ================= 中性 =================
            case NEUTRAL:
                // NOMI 待机眼：竖直椭圆描边 0 0，弯度比之前的 ∩ 收敛很多
                break;

            // ================= 笑 =================
            case HAPPY:
                // NOMI 招牌笑眼：半椭圆的 ∩ 弧，和参考图一致
                out.arcSpan = SPAN_SMILE;
                out.widthScale = 1.02f;
                out.offsetY = -0.02f;
                break;

            case LAUGHING:
                // 笑得更眯：弧面更扁、更宽
                out.arcSpan = SPAN_SMILE;
                out.heightScale = 0.85f;
                out.widthScale = 1.06f;
                out.offsetY = -0.03f;
                break;

            case FUNNY:
                // 笑到睁不开眼，压成两条扁弧
                out.arcSpan = 178f;
                out.heightScale = 0.70f;
                out.widthScale = 1.06f;
                out.offsetY = -0.05f;
                break;

            case LOVING:
                // 睁大一点的笑眼
                out.arcSpan = SPAN_SMILE;
                out.heightScale = 1.02f;
                out.widthScale = 1.08f;
                out.offsetY = -0.04f;
                break;

            case KISSY:
                out.arcSpan = 188f;
                out.widthScale = 1f;
                out.heightScale = 0.90f;
                out.offsetY = -0.02f;
                break;

            // ================= 得意 / 酷 =================
            case CONFIDENT:
                // 半眯的弧线，微微上挑
                out.arcSpan = 195f;
                out.widthScale = 1f;
                out.heightScale = 0.78f;
                out.tilt = raise * 7f;
                out.offsetY = -0.02f;
                break;

            case COOL:
                // 压成两条窄窄的弧，像一副墨镜的轮廓
                out.arcSpan = 185f;
                out.heightScale = 0.42f;
                out.widthScale = 1.06f;
                out.tilt = raise * 4f;
                out.offsetY = -0.01f;
                break;

            // ================= 调皮（左右不对称）=================
            case WINKING:
                // 闭的是右眼（用户视角），留左眼待机椭圆
                if (!isLeftEye) {
                    out.arcSpan = SPAN_SMILE;
                    out.heightScale = 0.28f;
                    out.widthScale = 1f;
                    out.offsetY = 0.04f;
                }
                break;

            case SILLY:
                if (!isLeftEye) {
                    out.arcSpan = SPAN_SMILE;
                    out.heightScale = 0.55f;
                    out.widthScale = 1f;
                    out.tilt = droop * 6f;
                    out.offsetY = -0.03f;
                }
                break;

            // ================= 负面 =================
            case SAD:
                // 整只椭圆眼往外耷拉、往下沉
                out.heightScale = 0.92f;
                out.tilt = droop * 12f;
                out.offsetY = 0.08f;
                break;

            case CRYING:
                // 挤成两条倾斜的扁弧
                out.arcSpan = 200f;
                out.heightScale = 0.62f;
                out.widthScale = 0.95f;
                out.tilt = droop * 20f;
                out.offsetY = 0.12f;
                break;

            case ANGRY:
                // 内眼角下压、外眼角上挑：斜着的椭圆眼
                out.widthScale = 0.76f;
                out.heightScale = 0.86f;
                out.tilt = raise * 16f;
                out.offsetY = 0.02f;
                break;

            // ================= 惊讶 =================
            case SURPRISED:
                // 整圈椭圆形描边 O，比待机眼更宽更圆
                out.arcSpan = SPAN_OVAL;
                out.widthScale = 1.0f;
                out.heightScale = 1.04f;
                break;

            case SHOCKED:
                out.arcSpan = SPAN_OVAL;
                out.widthScale = 1.12f;
                out.heightScale = 1.20f;
                out.offsetY = -0.02f;
                break;

            // ================= 其他 =================
            case EMBARRASSED:
                // 椭圆眼变小、往下躲，微微外耷
                out.widthScale = 0.68f;
                out.heightScale = 0.88f;
                out.offsetY = 0.12f;
                out.tilt = droop * 6f;
                break;

            case THINKING:
                // 一只眼待机睁着，另一只眼眯起来上瞟
                if (isLeftEye) {
                    out.offsetY = -0.03f;
                } else {
                    out.arcSpan = 190f;
                    out.heightScale = 0.62f;
                    out.widthScale = 1f;
                    out.tilt = droop * 9f;
                    out.offsetY = -0.07f;
                }
                break;

            case CONFUSED:
                // 翻白眼：椭圆眼整体上翻
                out.arcSpan = SPAN_OVAL;
                out.heightScale = 1.04f;
                out.offsetY = -0.14f;
                out.tilt = droop * 4f;
                break;

            case RELAXED:
                // 柔和的笑眼弧，但没有 HAPPY 那么扁
                out.arcSpan = 190f;
                out.heightScale = 0.75f;
                out.widthScale = 1.02f;
                out.offsetY = -0.02f;
                break;

            case SLEEPY:
                // 闭成两条浅浅的弧线
                out.arcSpan = SPAN_SMILE;
                out.widthScale = 0.95f;
                out.heightScale = 0.22f;
                out.tilt = droop * 5f;
                out.offsetY = 0.08f;
                break;

            case DELICIOUS:
                // 馋：笑眼往上瞟
                out.arcSpan = SPAN_SMILE;
                out.heightScale = 1.0f;
                out.widthScale = 1.06f;
                out.offsetY = -0.08f;
                break;

            default:
                break;
        }
    }

    // ================================================================
    //  生命周期：只在附着且可见时跑动画
    // ================================================================

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        // 必须停：不停的话页面退出后 Choreographer 回调还在跑，白烧电。
        // 项目里已经接了 LeakCanary，泄漏会直接报出来。
        stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            start();
        } else {
            stop();
        }
    }

    private void start() {
        if (running || !isAttachedToWindow()) return;
        running = true;
        lastFrameMs = 0L;
        // 回到前台时重新掷一次间隔，避免"一回来就眨眼"
        scheduleNextBlink(nowMs());
        Choreographer.getInstance().postFrameCallback(frameCallback);
    }

    private void stop() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(frameCallback);
    }

    // ================================================================
    //  每帧演进
    // ================================================================

    private void step(long now) {
        // ---- 眨眼 ----
        // 待机双眨眼的第二下
        if (secondBlinkAt > 0L && now >= secondBlinkAt && blinkStartedAt < 0L) {
            secondBlinkAt = -1L;
            blinkStartedAt = now;
        }
        if (blinkStartedAt < 0L && now >= nextBlinkAt) {
            blinkStartedAt = now;
        }
        if (blinkStartedAt >= 0L) {
            float p = (now - blinkStartedAt) / (float) BLINK_DURATION_MS;
            if (p >= 1f) {
                blinkLid = 1f;
                blinkStartedAt = -1L;
                scheduleNextBlink(now);
            } else {
                blinkLid = blinkCurve(p);
            }
        }

        // ---- 情绪插值 ----
        // 用指数逼近而不是线性插值：帧率变化时表现一致，
        // 而且永远不会有"过冲"（表情回弹一下看着很假）。
        long dt = 100L;
        float alpha = 1f;
        if (lastFrameMs > 0L) {
            dt = Math.min(now - lastFrameMs, 100L);   // 卡顿时按 100ms 封顶，避免直接跳到位
            alpha = 1f - (float) Math.exp(-dt / EMOTION_TAU_MS);
        }
        lastFrameMs = now;
        emotionAgeMs += dt;

        approach(leftExpr, targetLeft, alpha);
        approach(rightExpr, targetRight, alpha);

        // ---- 视线跟随 ----
        // 长时间检测不到人脸才回中；脸只是短暂漏检时保持原位
        if (lastFaceSeenAt > 0L && now - lastFaceSeenAt > FACE_LOST_GRACE_MS) {
            targetGazeX = 0f;
            targetGazeY = 0f;
        }
        // 视线有自己的时间常数：跟手动作不能像换表情那样慢慢化过去
        float gazeAlpha = 1f - (float) Math.exp(-dt / GAZE_TAU_MS);
        gazeX += (targetGazeX - gazeX) * gazeAlpha;
        gazeY += (targetGazeY - gazeY) * gazeAlpha;

        // ---- 说话音量 ----
        // 音频流停了外部未必会记得清零，超时自动回落
        if (lastVoiceUpdateAt > 0L && now - lastVoiceUpdateAt > SPEECH_TIMEOUT_MS) {
            targetVoiceLevel = 0f;
        }
        float voiceAlpha = 1f - (float) Math.exp(-dt / SPEECH_TAU_MS);
        voiceLevel += (targetVoiceLevel - voiceLevel) * voiceAlpha;

        // ---- 待机自发小动作 ----
        updateIdle(now, dt);

        // ---- 呼吸 ----
        breathPhase = (now % BREATH_PERIOD_MS) / (float) BREATH_PERIOD_MS;
    }

    // ================================================================
    //  待机小动作（idle director）
    // ================================================================

    private void updateIdle(long now, long dt) {
        if (idleAction != IDLE_NONE) {
            if (now - idleStartedAt >= idleDurationMs) {
                finishIdleAction(now);
            }
        } else if (canStartIdle(now) && now >= nextIdleAt) {
            startRandomIdle(now);
        }

        // 待机视线偏移也要平滑，不能瞬移
        float idleAlpha = 1f - (float) Math.exp(-dt / IDLE_GAZE_TAU_MS);
        idleGazeX += (idleGazeTargetX - idleGazeX) * idleAlpha;
        idleGazeY += (idleGazeTargetY - idleGazeY) * idleAlpha;
    }

    private boolean canStartIdle(long now) {
        // 只在"待机且安静"时自娱自乐：不在说话、不在眨眼中
        if (emotion != Emotion.NEUTRAL) return false;
        if (voiceLevel > 0.04f || targetVoiceLevel > 0.04f) return false;
        if (blinkStartedAt >= 0L || secondBlinkAt > 0L) return false;
        return now - emotionSetAt >= IDLE_SETTLE_MS;
    }

    private static long randomIdleGap() {
        return IDLE_MIN_GAP_MS
                + (long) (Math.random() * (IDLE_MAX_GAP_MS - IDLE_MIN_GAP_MS));
    }

    private static long rand(long range) {
        return (long) (Math.random() * range);
    }

    private void triggerBlink(long now) {
        if (blinkStartedAt < 0L) {
            blinkStartedAt = now;
        }
    }

    private void startRandomIdle(long now) {
        idleStartedAt = now;
        idleGazeTargetX = 0f;
        idleGazeTargetY = 0f;
        applyEmotion(Emotion.NEUTRAL, targetLeft, true);
        applyEmotion(Emotion.NEUTRAL, targetRight, false);

        int r = (int) (Math.random() * 100);
        if (r < 15) {
            // 瞟左边
            idleAction = IDLE_LOOK_LEFT;
            idleGazeTargetX = -0.85f;
            idleDurationMs = 520 + rand(320);
        } else if (r < 30) {
            // 瞟右边
            idleAction = IDLE_LOOK_RIGHT;
            idleGazeTargetX = 0.85f;
            idleDurationMs = 520 + rand(320);
        } else if (r < 40) {
            // 抬头看看
            idleAction = IDLE_LOOK_UP;
            idleGazeTargetY = -1.0f;
            targetLeft.heightScale = 1.05f;
            targetRight.heightScale = 1.05f;
            idleDurationMs = 650 + rand(300);
        } else if (r < 54) {
            // 偷偷笑一下
            idleAction = IDLE_SMILE;
            applyEmotion(Emotion.HAPPY, targetLeft, true);
            applyEmotion(Emotion.HAPPY, targetRight, false);
            idleDurationMs = 880 + rand(450);
            triggerBlink(now);
        } else if (r < 67) {
            // 好奇：一只眼眯起来，像"嗯？"
            idleAction = IDLE_CURIOUS;
            idleGazeTargetY = -0.35f;
            targetLeft.offsetY = -0.02f;
            targetRight.arcSpan = 190f;
            targetRight.heightScale = 0.58f;
            targetRight.widthScale = 1f;
            targetRight.tilt = -9f;
            targetRight.offsetY = -0.06f;
            idleDurationMs = 900 + rand(450);
            triggerBlink(now);
        } else if (r < 77) {
            // 快速眨一只眼
            idleAction = IDLE_WINK;
            targetRight.arcSpan = SPAN_SMILE;
            targetRight.heightScale = 0.26f;
            targetRight.widthScale = 1f;
            targetRight.offsetY = 0.04f;
            idleDurationMs = 420 + rand(180);
        } else if (r < 87) {
            // 连眨两下
            idleAction = IDLE_DOUBLE_BLINK;
            idleDurationMs = 420;
            triggerBlink(now);
            secondBlinkAt = now + IDLE_DOUBLE_BLINK_GAP_MS;
        } else if (r < 94) {
            // 旁边冒个小闪光
            idleAction = IDLE_TWINKLE;
            idleDurationMs = 1200 + rand(300);
        } else {
            // 伸个懒腰：眼睛先拉长一点
            idleAction = IDLE_STRETCH;
            targetLeft.heightScale = 1.07f;
            targetRight.heightScale = 1.07f;
            targetLeft.widthScale = NEUTRAL_WIDTH_SCALE * 0.97f;
            targetRight.widthScale = NEUTRAL_WIDTH_SCALE * 0.97f;
            idleDurationMs = 780 + rand(220);
        }
    }

    private void finishIdleAction(long now) {
        int finished = idleAction;
        idleAction = IDLE_NONE;
        idleGazeTargetX = 0f;
        idleGazeTargetY = 0f;
        secondBlinkAt = -1L;
        // 回到当前情绪对应的眼型（此时一定是 NEUTRAL）
        applyEmotion(emotion, targetLeft, true);
        applyEmotion(emotion, targetRight, false);
        // 变了眼型的动作收尾时也眨一下，用眨眼盖住回弹的形变
        if (finished == IDLE_SMILE || finished == IDLE_CURIOUS
                || finished == IDLE_WINK || finished == IDLE_STRETCH) {
            triggerBlink(now);
        }
        nextIdleAt = now + randomIdleGap();
    }

    /** 外部情绪打断待机动作时清理状态；目标的恢复交给调用方。 */
    private void cancelIdleAction() {
        idleAction = IDLE_NONE;
        idleGazeTargetX = 0f;
        idleGazeTargetY = 0f;
        secondBlinkAt = -1L;
    }

    private static void approach(Expression cur, Expression target, float alpha) {
        cur.arcSpan += (target.arcSpan - cur.arcSpan) * alpha;
        cur.widthScale += (target.widthScale - cur.widthScale) * alpha;
        cur.heightScale += (target.heightScale - cur.heightScale) * alpha;
        cur.tilt += (target.tilt - cur.tilt) * alpha;
        cur.offsetY += (target.offsetY - cur.offsetY) * alpha;
    }

    private void scheduleNextBlink(long now) {
        nextBlinkAt = now + BLINK_MIN_GAP_MS
                + (long) (Math.random() * (BLINK_MAX_GAP_MS - BLINK_MIN_GAP_MS));
    }

    /**
     * 眨眼的开合曲线，返回 [0,1] 的眼睑开度。
     *
     * <p>闭合段比睁开段短 —— 真人上眼睑落下来就是比抬起来快，
     * 用匀速或者对称曲线一眼就能看出是假的。
     */
    private static float blinkCurve(float p) {
        if (p < BLINK_CLOSE_RATIO) {
            return 1f - smoothStep(p / BLINK_CLOSE_RATIO);   // 1 → 0
        }
        return smoothStep((p - BLINK_CLOSE_RATIO) / (1f - BLINK_CLOSE_RATIO)); // 0 → 1
    }

    private static float smoothStep(float t) {
        return t * t * (3f - 2f * t);
    }

    // ================================================================
    //  绘制
    // ================================================================

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = resolveSize(Math.round(dp(DEFAULT_WIDTH_DP)), widthMeasureSpec);
        int h = resolveSize(Math.round(dp(DEFAULT_HEIGHT_DP)), heightMeasureSpec);
        // 两只眼睛是横向排布的，太窄会叠在一起，兜一个最小宽度。
        // 只在宽度不是硬性指定时才兜底，否则会跟布局里写死的尺寸打架。
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.EXACTLY) {
            w = Math.max(w, Math.round(dp(DEFAULT_WIDTH_DP) * 0.5f));
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;

        float breathRad = breathPhase * 2.0f * (float) Math.PI;
        // 呼吸：整体尺寸的极缓慢起伏
        float breath = 1f + BREATH_AMPLITUDE * (float) Math.sin(breathRad);
        // 说话时眼睛微微膨胀、线宽略微变粗
        float scale = breath * (1f + SPEECH_SCALE * voiceLevel);

        float eyeW = w * EYE_WIDTH_RATIO * scale;
        float eyeH = h * EYE_HEIGHT_RATIO * scale;
        float gap = eyeW * EYE_GAP_RATIO;

        eyePaint.setStrokeWidth(eyeW * STROKE_WIDTH_RATIO
                * (1f + SPEECH_STROKE_BOOST * voiceLevel));
        float accentStroke = eyeW * STROKE_WIDTH_RATIO * 0.58f;
        accentPaint.setStrokeWidth(accentStroke);

        float centerY = h / 2f;
        float leftCx = w / 2f - gap / 2f;
        float rightCx = w / 2f + gap / 2f;

        // 大笑时上下轻弹：只有眼型形变没有二级动作，表情会像一张静止的图
        float bounce = 0f;
        if (emotion == Emotion.LAUGHING || emotion == Emotion.FUNNY) {
            float ramp = clamp((emotionAgeMs - 120L) / 250f, 0f, 1f);
            float freq = emotion == Emotion.LAUGHING ? 3.2f : 4.0f;
            float amp = emotion == Emotion.LAUGHING ? 0.032f : 0.026f;
            bounce = (float) Math.sin(emotionAgeMs / 1000.0 * 2.0 * Math.PI * freq) * amp * ramp;
        }

        drawEye(canvas, leftCx, centerY, eyeW, eyeH, leftExpr, bounce);
        drawEye(canvas, rightCx, centerY, eyeW, eyeH, rightExpr, bounce);
        drawAccents(canvas, eyeW, eyeH, leftCx, rightCx, centerY);
    }

    private void drawEye(Canvas canvas, float cx, float cy,
                         float w, float h, Expression e, float extraOffsetY) {
        float eyeW = w * e.widthScale;
        float eyeH = h * e.heightScale;

        // 视线偏移：人脸追踪 + 待机扫视叠加。两只眼同向移动，看起来才像"在看"
        float gx = clamp(gazeX + idleGazeX, -1.15f, 1.15f);
        float gy = clamp(gazeY + idleGazeY, -1.15f, 1.15f);
        cx += gx * eyeW * GAZE_X_RANGE;
        cy += gy * eyeH * GAZE_Y_RANGE;

        float rx = eyeW * 0.5f;
        // 眨眼把椭圆弧的垂直半径压到 0，弧线就自然摊平成一条圆头横线
        float ry = eyeH * 0.5f * blinkLid;
        float span = clamp(e.arcSpan, 1f, 360f);

        // 弧线绕椭圆中心画，张角大于 180° 时下半截会伸到中心以下。
        // 算出形状的视觉中心，再平移椭圆让视觉中心落在 cy 上。
        float halfRad = (float) Math.toRadians(span * 0.5f);
        float midShift = ry * (1f + (float) Math.cos(halfRad)) * 0.5f;

        int save = canvas.save();
        canvas.translate(cx, cy + (e.offsetY + extraOffsetY) * eyeH);
        // 约定 tilt 正值 = 左端低右端高，而 Canvas.rotate 正值是顺时针，
        // 会把左端抬高，所以取负号。
        canvas.rotate(-e.tilt);
        canvas.translate(0f, midShift);

        if (ry < 0.5f) {
            // 完全闭合：直接画横线，避免零高度椭圆的退化路径
            canvas.drawLine(-rx, 0f, rx, 0f, eyePaint);
        } else {
            arcRect.set(-rx, -ry, rx, ry);
            eyePath.reset();
            // 以正上方（270°）为中心向两边展开，180° 即半椭圆 ∩
            eyePath.addArc(arcRect, 270f - span * 0.5f, span);
            canvas.drawPath(eyePath, eyePaint);
        }
        canvas.restoreToCount(save);
    }

    // ================================================================
    //  小装饰：线稿话筒 / 情绪道具 / 待机闪光
    // ================================================================

    private void drawAccents(Canvas canvas, float eyeW, float eyeH,
                             float leftCx, float rightCx, float centerY) {
        long now = nowMs();
        float t = (now % 3_600_000L) / 1000f;
        float topY = centerY - eyeH * 0.50f;
        float appear = clamp(emotionAgeMs / 220f, 0f, 1f);

        if (appear <= 0f) return;
        int alpha255 = Math.round(255f * appear);

        switch (emotion) {
            case LOVING:
            case KISSY: {
                float pulse = 1f + 0.08f * (float) Math.sin(t * 3f);
                float r = eyeW * (emotion == Emotion.LOVING ? 0.16f : 0.13f) * pulse;
                float hx = rightCx + eyeW * 0.44f;
                float hy = topY - eyeH * 0.02f
                        + (float) Math.sin(t * 1.6f) * eyeH * 0.04f;
                accentPaint.setAlpha(alpha255);
                addHeart(hx, hy, r);
                canvas.drawPath(accentPath, accentPaint);
                break;
            }

            case CRYING: {
                // 两只眼下面各两条交错下落的眼泪
                float baseY = centerY + eyeH * 0.30f;
                for (int side = 0; side < 2; side++) {
                    float ex = side == 0 ? leftCx : rightCx;
                    for (int k = 0; k < 2; k++) {
                        float p = (t * 0.75f + k * 0.5f + side * 0.25f) % 1f;
                        float a = p < 0.15f ? p / 0.15f : (1f - p) / 0.85f;
                        float dropX = ex + (k == 0 ? -1f : 1f) * eyeW * 0.10f;
                        float dropY = baseY + p * eyeH * 0.40f;
                        accentPaint.setAlpha(Math.round(225f * appear * clamp(a, 0f, 1f)));
                        addTear(dropX, dropY, eyeW * 0.09f * (1f - 0.2f * p));
                        canvas.drawPath(accentPath, accentPaint);
                    }
                }
                break;
            }

            case FUNNY: {
                // 笑出眼泪：外眼角挂两滴
                for (int side = 0; side < 2; side++) {
                    float p = (t * 0.6f + side * 0.5f) % 1f;
                    float a = p < 0.15f ? p / 0.15f : (1f - p) / 0.85f;
                    float dropX = (side == 0 ? leftCx : rightCx)
                            + (side == 0 ? -1f : 1f) * eyeW * 0.34f;
                    float dropY = centerY + eyeH * 0.02f + p * eyeH * 0.26f;
                    accentPaint.setAlpha(Math.round(220f * appear * clamp(a, 0f, 1f)));
                    addTear(dropX, dropY, eyeW * 0.08f);
                    canvas.drawPath(accentPath, accentPaint);
                }
                break;
            }

            case SLEEPY: {
                // 右上方飘起来的 Z z z
                for (int k = 0; k < 3; k++) {
                    float p = (t * 0.32f + k * 0.33f) % 1f;
                    float a = p < 0.2f ? p / 0.2f : (1f - p) / 0.8f;
                    float r = eyeW * (0.12f - k * 0.02f);
                    float zx = rightCx + eyeW * 0.40f + p * eyeW * 0.14f + k * eyeW * 0.05f;
                    float zy = centerY - eyeH * 0.22f - p * eyeH * 0.36f - k * eyeW * 0.04f;
                    accentPaint.setAlpha(Math.round(230f * appear * clamp(a, 0f, 1f)));
                    addZ(zx, zy, r);
                    canvas.drawPath(accentPath, accentPaint);
                }
                break;
            }

            case THINKING:
            case CONFUSED: {
                // 右上方的小问号，轻轻晃
                float r = eyeW * 0.17f;
                float qx = rightCx + eyeW * 0.40f
                        + (float) Math.sin(t * 1.8f) * eyeW * 0.03f;
                float qy = topY + eyeH * 0.02f
                        + (float) Math.sin(t * 2.3f) * eyeH * 0.025f;
                accentPaint.setAlpha(alpha255);
                addQuestion(qx, qy, r);
                canvas.drawPath(accentPath, accentPaint);
                canvas.drawPoint(qx, qy + r * 0.95f, accentPaint);
                break;
            }

            case SURPRISED:
            case SHOCKED: {
                float r = eyeW * (emotion == Emotion.SHOCKED ? 0.19f : 0.16f);
                float ex = rightCx + eyeW * 0.42f;
                float ey = topY + eyeH * 0.02f;
                accentPaint.setAlpha(alpha255);
                addExclamation(ex, ey, r);
                canvas.drawPath(accentPath, accentPaint);
                canvas.drawPoint(ex, ey + r * 0.85f, accentPaint);
                break;
            }

            case EMBARRASSED: {
                // 右上方一滴慢慢往下滑的汗
                float drip = (t * 0.45f) % 1f;
                float sy = topY + eyeH * 0.06f + drip * eyeH * 0.10f;
                accentPaint.setAlpha(Math.round(230f * appear));
                addTear(rightCx + eyeW * 0.42f, sy, eyeW * 0.09f);
                canvas.drawPath(accentPath, accentPaint);
                // 眼睛下面三条腮红斜线
                accentPaint.setAlpha(Math.round(170f * appear));
                float blushY = centerY + eyeH * 0.62f;
                for (int side = 0; side < 2; side++) {
                    float ex = side == 0 ? leftCx : rightCx;
                    for (int k = -1; k <= 1; k++) {
                        float bx = ex + k * eyeW * 0.10f;
                        float half = eyeW * 0.055f;
                        canvas.drawLine(bx + half * 0.45f, blushY - half,
                                bx - half * 0.45f, blushY + half, accentPaint);
                    }
                }
                break;
            }

            case ANGRY: {
                // 两侧往上飘的小蒸汽
                for (int side = 0; side < 2; side++) {
                    float p = (t * 0.9f + side * 0.5f) % 1f;
                    float a = p < 0.2f ? p / 0.2f : (1f - p) / 0.8f;
                    float sx = (side == 0 ? leftCx : rightCx)
                            + (side == 0 ? -1f : 1f) * eyeW * 0.30f;
                    float sy = centerY - eyeH * 0.28f - p * eyeH * 0.22f;
                    accentPaint.setAlpha(Math.round(220f * appear * clamp(a, 0f, 1f)));
                    addSteam(sx, sy, eyeW * 0.11f);
                    canvas.drawPath(accentPath, accentPaint);
                }
                break;
            }

            case HAPPY:
            case LAUGHING:
            case DELICIOUS:
            case COOL:
            case CONFIDENT:
            case WINKING:
            case SILLY: {
                // 小闪光：闪一下停一下，别做成一直亮
                float tw = 0.7f + 0.3f * (float) Math.sin(t * 4.2f);
                accentPaint.setAlpha(Math.round(230f * appear));
                addSparkle(rightCx + eyeW * 0.44f, topY + eyeH * 0.04f,
                        eyeW * 0.12f * tw);
                canvas.drawPath(accentPath, accentPaint);
                if (emotion == Emotion.HAPPY || emotion == Emotion.LAUGHING
                        || emotion == Emotion.COOL) {
                    addSparkle(leftCx - eyeW * 0.40f,
                            topY + eyeH * 0.10f + eyeH * 0.02f * (float) Math.cos(t * 3.1f),
                            eyeW * 0.08f * (1.15f - 0.3f * tw));
                    canvas.drawPath(accentPath, accentPaint);
                }
                break;
            }

            default:
                break;
        }

        // ---- 待机点缀：偶尔冒一下小闪光 / 偷笑时旁边飘一颗星 ----
        if (idleAction == IDLE_TWINKLE || idleAction == IDLE_SMILE) {
            float p = clamp((now - idleStartedAt) / (float) idleDurationMs, 0f, 1f);
            float a = (float) Math.sin(p * Math.PI);
            if (a > 0f) {
                accentPaint.setAlpha(Math.round(220f * a));
                float r = eyeW * 0.11f * (0.6f + 0.4f * a);
                addSparkle(leftCx - eyeW * 0.40f,
                        topY + eyeH * 0.04f - p * eyeH * 0.08f, r);
                canvas.drawPath(accentPath, accentPaint);
                addSparkle(rightCx + eyeW * 0.44f,
                        topY + eyeH * 0.12f - p * eyeH * 0.06f, r * 0.75f);
                canvas.drawPath(accentPath, accentPaint);
            }
        }
    }

    private void addHeart(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x, y + 0.72f * r);
        accentPath.cubicTo(x - 0.95f * r, y + 0.15f * r, x - 1.05f * r, y - 0.70f * r,
                x - 0.50f * r, y - 0.72f * r);
        accentPath.cubicTo(x - 0.20f * r, y - 0.74f * r, x, y - 0.48f * r,
                x, y - 0.28f * r);
        accentPath.cubicTo(x, y - 0.48f * r, x + 0.20f * r, y - 0.74f * r,
                x + 0.50f * r, y - 0.72f * r);
        accentPath.cubicTo(x + 1.05f * r, y - 0.70f * r, x + 0.95f * r, y + 0.15f * r,
                x, y + 0.72f * r);
        accentPath.close();
    }

    private void addTear(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x, y - r);
        accentPath.cubicTo(x + 0.35f * r, y - 0.40f * r, x + 0.72f * r, y, x + 0.62f * r, y + 0.38f * r);
        accentPath.cubicTo(x + 0.50f * r, y + 0.85f * r, x - 0.50f * r, y + 0.85f * r, x - 0.62f * r, y + 0.38f * r);
        accentPath.cubicTo(x - 0.72f * r, y, x - 0.35f * r, y - 0.40f * r, x, y - r);
        accentPath.close();
    }

    private void addZ(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x - r, y - r);
        accentPath.lineTo(x + r, y - r);
        accentPath.lineTo(x - r, y + r);
        accentPath.lineTo(x + r, y + r);
    }

    private void addSparkle(float x, float y, float r) {
        accentPath.reset();
        float k = 0.18f * r;
        accentPath.moveTo(x, y - r);
        accentPath.quadTo(x + k, y - k, x + r, y);
        accentPath.quadTo(x + k, y + k, x, y + r);
        accentPath.quadTo(x - k, y + k, x - r, y);
        accentPath.quadTo(x - k, y - k, x, y - r);
        accentPath.close();
    }

    private void addQuestion(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x - 0.55f * r, y - 0.25f * r);
        accentPath.cubicTo(x - 0.55f * r, y - 0.95f * r,
                x + 0.55f * r, y - 1.05f * r,
                x + 0.55f * r, y - 0.30f * r);
        accentPath.cubicTo(x + 0.55f * r, y + 0.10f * r,
                x, y + 0.15f * r,
                x, y + 0.55f * r);
    }

    private void addExclamation(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x, y - r);
        accentPath.lineTo(x, y + r * 0.25f);
    }

    private void addSteam(float x, float y, float r) {
        accentPath.reset();
        accentPath.moveTo(x, y + r);
        accentPath.cubicTo(x - r * 0.8f, y + r * 0.35f,
                x + r * 0.8f, y - r * 0.35f,
                x, y - r);
    }
}
