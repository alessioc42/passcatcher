package dev.alessioc42.passcatcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.View;

import java.util.Arrays;

/**
 * Renders a Code128Encoder boolean bar array crisply with 10-module horizontal quiet zones
 * and contiguous run-merged rectangles. Wraps narrow-screen warnings with StaticLayout so
 * localized/scaled text never clips, and updates TalkBack contentDescription.
 */
public final class Code128View extends View {
    private final Paint paint = new Paint();
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private boolean[] bars;
    private boolean fullscreenMode;
    private CharSequence baseDescription;
    private boolean lastTooNarrow;

    public Code128View(Context context) {
        super(context);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
        textPaint.setColor(0xFF374151);
        textPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 12f, context.getResources().getDisplayMetrics()));
    }

    public void setFullscreenMode(boolean fullscreen) {
        this.fullscreenMode = fullscreen;
        updateAccessibilityState(getWidth());
        invalidate();
    }

    public void setBaseContentDescription(CharSequence desc) {
        this.baseDescription = desc;
        updateAccessibilityState(getWidth());
    }

    public void setBars(boolean[] bars) {
        this.bars = bars == null ? null : Arrays.copyOf(bars, bars.length);
        updateAccessibilityState(getWidth());
        requestLayout();
        invalidate();
    }

    public boolean isTooNarrowForCurrentSize() {
        return lastTooNarrow;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateAccessibilityState(w);
    }

    private void updateAccessibilityState(int w) {
        boolean narrow = false;
        if (bars != null && bars.length > 0 && w > 0) {
            int availW = w - getPaddingLeft() - getPaddingRight();
            int totalModules = bars.length + 20;
            if (availW > 0) {
                narrow = (availW / totalModules) < 1;
            }
        }
        lastTooNarrow = narrow;
        if (narrow) {
            setContentDescription(getNarrowWarningMessage());
        } else if (baseDescription != null) {
            setContentDescription(baseDescription);
        }
    }

    private String getNarrowWarningMessage() {
        return getContext().getString(fullscreenMode
                ? R.string.too_narrow_barcode_fullscreen
                : R.string.too_narrow_barcode);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredW = (bars != null ? (bars.length + 20) * 3 : 320) + getPaddingLeft() + getPaddingRight();
        int desiredH = Math.round(96 * getResources().getDisplayMetrics().density) + getPaddingTop() + getPaddingBottom();
        desiredW = Math.max(desiredW, getSuggestedMinimumWidth());
        desiredH = Math.max(desiredH, getSuggestedMinimumHeight());
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), resolveSize(desiredH, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.WHITE);
        if (bars == null || bars.length == 0) return;

        int padV = Math.max(getPaddingTop(), Math.round(8 * getResources().getDisplayMetrics().density));
        int availW = getWidth() - getPaddingLeft() - getPaddingRight();
        int availH = getHeight() - padV - Math.max(getPaddingBottom(), Math.round(8 * getResources().getDisplayMetrics().density));
        if (availW <= 0 || availH <= 0) return;

        int quiet = 10;
        int totalModules = bars.length + quiet * 2;
        int modulePx = availW / totalModules;

        if (modulePx < 1) {
            drawWrappedWarning(canvas, getNarrowWarningMessage(), availW, availH, padV);
            return;
        }

        paint.setColor(Color.BLACK);
        int top = padV;
        int bottom = padV + availH;
        int drawnW = totalModules * modulePx;
        int offsetX = getPaddingLeft() + (availW - drawnW) / 2;

        int i = 0;
        while (i < bars.length) {
            if (!bars[i]) {
                i++;
                continue;
            }
            int start = i;
            while (i < bars.length && bars[i]) i++;
            int left = offsetX + (start + quiet) * modulePx;
            int right = offsetX + (i + quiet) * modulePx;
            canvas.drawRect(left, top, right, bottom, paint);
        }
    }

    private void drawWrappedWarning(Canvas canvas, String msg, int availW, int availH, int padV) {
        int textWidth = Math.max(1, availW - 16);
        StaticLayout layout = StaticLayout.Builder.obtain(msg, 0, msg.length(), textPaint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .build();
        canvas.save();
        float dx = getPaddingLeft() + (availW - textWidth) / 2f;
        float dy = padV + Math.max(0f, (availH - layout.getHeight()) / 2f);
        canvas.translate(dx, dy);
        layout.draw(canvas);
        canvas.restore();
    }
}
