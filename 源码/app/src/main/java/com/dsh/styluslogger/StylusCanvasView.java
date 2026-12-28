package com.dsh.styluslogger;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

/**
 * A deliberately simple ink canvas. It exists so the participant can write
 * with the real system stylus stack while the raw MotionEvent stream is saved.
 * No smoothing, interpolation, prediction or palm-rejection logic is added.
 */
final class StylusCanvasView extends View {
    interface EventListener {
        void onStylusMotion(MotionEvent event);
    }

    private static final String HINT_TEXT =
            "模块一 · 复现并记录问题\n"
            + "全程只用电池：不要插充电器、USB 或充电宝，插着电通常不会复现。\n"
            + "用焦点笔在白色画布反复写字、画横线：先贴着屏幕画一段，再抬到约 1 mm 悬空继续划。\n"
            + "目标是让“隔空还在出墨 / 拉丝 / 连笔”出现，换不同速度和方向多试几次，尽量触发 8～10 次。\n"
            + "每次看到明显异常，用指腹点“标记异常”（不要用笔点按钮）；写完后点“停止并保存”。\n"
            + "最后点“分享诊断TXT”，把报告发给分析助手 / AI：它会解释原因并给出三个参数的建议值。";

    private final Paint inkPaint;
    private final TextPaint hintPaint;
    private final Path inkPath = new Path();
    private final float density;
    private EventListener eventListener;
    private int activePointerId = -1;
    private boolean hasInk = false;

    StylusCanvasView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setBackgroundColor(Color.WHITE);
        setFocusable(true);
        setFocusableInTouchMode(true);

        inkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        inkPaint.setColor(Color.rgb(17, 24, 39));
        inkPaint.setStyle(Paint.Style.STROKE);
        inkPaint.setStrokeWidth(dp(3.2f));
        inkPaint.setStrokeCap(Paint.Cap.ROUND);
        inkPaint.setStrokeJoin(Paint.Join.ROUND);

        hintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        hintPaint.setColor(Color.rgb(148, 163, 184));
        hintPaint.setTextSize(sp(18f));
        hintPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
    }

    void setEventListener(EventListener listener) {
        eventListener = listener;
    }

    void clearCanvas() {
        inkPath.reset();
        activePointerId = -1;
        hasInk = false;
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (eventListener != null) eventListener.onStylusMotion(event);

        final int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                if (isInkTool(event.getToolType(index))) {
                    activePointerId = event.getPointerId(index);
                    inkPath.moveTo(event.getX(index), event.getY(index));
                    hasInk = true;
                    invalidate();
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (activePointerId != -1) {
                    int index = event.findPointerIndex(activePointerId);
                    if (index >= 0 && isInkTool(event.getToolType(index))) {
                        for (int h = 0; h < event.getHistorySize(); h++) {
                            inkPath.lineTo(event.getHistoricalX(index, h), event.getHistoricalY(index, h));
                        }
                        inkPath.lineTo(event.getX(index), event.getY(index));
                        invalidate();
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int index = event.getActionIndex();
                if (event.getPointerId(index) == activePointerId) {
                    activePointerId = -1;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                activePointerId = -1;
                break;
            default:
                break;
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawPath(inkPath, inkPaint);
        if (!hasInk) {
            float marginX = dp(28f);
            float marginY = dp(32f);
            int maxWidth = Math.max(1, getWidth() - Math.round(marginX * 2f));
            StaticLayout layout = StaticLayout.Builder
                    .obtain(HINT_TEXT, 0, HINT_TEXT.length(), hintPaint, maxWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(dp(8f), 1.0f)
                    .setIncludePad(false)
                    .build();
            canvas.save();
            canvas.translate(marginX, marginY);
            layout.draw(canvas);
            canvas.restore();
        }
    }

    private static boolean isInkTool(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER;
    }

    private float dp(float value) {
        return value * density;
    }

    private float sp(float value) {
        return value * getResources().getDisplayMetrics().scaledDensity;
    }
}
