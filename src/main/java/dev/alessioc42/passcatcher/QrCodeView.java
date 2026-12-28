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

/**
 * Renders a QrCodeEncoder.QrMatrix crisply with a 4-module quiet zone on a white background.
 * Refuses sub-pixel fractional rendering (< 1px/module), wraps narrow-screen warnings with
 * StaticLayout so localized/scaled text never clips, and updates TalkBack contentDescription.
 */
public final class QrCodeView extends View {
    private final Paint paint = new Paint();
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private QrCodeEncoder.QrMatrix matrix;
    private boolean fullscreenMode;
    private CharSequence baseDescription;
    private boolean lastTooNarrow;

    public QrCodeView(Context context) {
        super(context);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
        textPaint.setColor(0xFF374151);
        textPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 12f, context.getResources().getDisplayMetrics()));
    }

    public void setFullscreenMode(boolean fullscreen) {
        this.fullscreenMode = fullscreen;
        updateAccessibilityState(getWidth(), getHeight());
        invalidate();
    }

    public void setBaseContentDescription(CharSequence desc) {
        this.baseDescription = desc;
        updateAccessibilityState(getWidth(), getHeight());
    }

    public void setMatrix(QrCodeEncoder.QrMatrix matrix) {
        this.matrix = matrix;
        updateAccessibilityState(getWidth(), getHeight());
        requestLayout();
        invalidate();
    }

    public boolean isTooNarrowForCurrentSize() {
        return lastTooNarrow;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateAccessibilityState(w, h);
    }

    private void updateAccessibilityState(int w, int h) {
        boolean narrow = false;
        if (matrix != null && w > 0 && h > 0) {
            int availW = w - getPaddingLeft() - getPaddingRight();
            int availH = h - getPaddingTop() - getPaddingBottom();
            int totalModules = matrix.size + 8;
            if (availW > 0 && availH > 0) {
                narrow = (Math.min(availW, availH) / totalModules) < 1;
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
        int wm = MeasureSpec.getMode(widthMeasureSpec);
        int hm = MeasureSpec.getMode(heightMeasureSpec);
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int padW = getPaddingLeft() + getPaddingRight();
        int padH = getPaddingTop() + getPaddingBottom();

        int defaultSize = matrix != null ? (matrix.size + 8) * 6 : 200;
        int size;
        if (wm == MeasureSpec.UNSPECIFIED && hm == MeasureSpec.UNSPECIFIED) {
            size = defaultSize + Math.max(padW, padH);
        } else if (wm == MeasureSpec.UNSPECIFIED) {
            size = h;
        } else if (hm == MeasureSpec.UNSPECIFIED) {
            size = w;
        } else {
            size = Math.min(w, h);
        }
        int minSize = Math.max(getSuggestedMinimumWidth(), getSuggestedMinimumHeight());
        size = Math.max(size, minSize);
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.WHITE);
        if (matrix == null) return;

        int availW = getWidth() - getPaddingLeft() - getPaddingRight();
        int availH = getHeight() - getPaddingTop() - getPaddingBottom();
        if (availW <= 0 || availH <= 0) return;

        int quiet = 4;
        int totalModules = matrix.size + quiet * 2;
        int viewSize = Math.min(availW, availH);
        int modulePx = viewSize / totalModules;

        if (modulePx < 1) {
            drawWrappedWarning(canvas, getNarrowWarningMessage(), availW, availH);
            return;
        }

        paint.setColor(Color.BLACK);
        int drawnSize = totalModules * modulePx;
        int offsetX = getPaddingLeft() + (availW - drawnSize) / 2;
        int offsetY = getPaddingTop() + (availH - drawnSize) / 2;

        for (int y = 0; y < matrix.size; y++) {
            int top = offsetY + (y + quiet) * modulePx;
            for (int x = 0; x < matrix.size; x++) {
                if (matrix.modules[y][x]) {
                    int left = offsetX + (x + quiet) * modulePx;
                    canvas.drawRect(left, top, left + modulePx, top + modulePx, paint);
                }
            }
        }
    }

    private void drawWrappedWarning(Canvas canvas, String msg, int availW, int availH) {
        int textWidth = Math.max(1, availW - 16);
        StaticLayout layout = StaticLayout.Builder.obtain(msg, 0, msg.length(), textPaint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .build();
        canvas.save();
        float dx = getPaddingLeft() + (availW - textWidth) / 2f;
        float dy = getPaddingTop() + Math.max(0f, (availH - layout.getHeight()) / 2f);
        canvas.translate(dx, dy);
        layout.draw(canvas);
        canvas.restore();
    }
}
