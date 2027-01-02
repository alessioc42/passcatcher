package dev.alessioc42.passcatcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * A pass drawn as a ticket in the issuer's colour. The list and the pass page both use it, so the
 * card can grow from one into the other. With a perforation it also has notches at both sides.
 */
final class TicketView extends LinearLayout {
    static final int DEFAULT_BACKGROUND = 0xFF1A1E2A;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dashes = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();
    private final Path notches = new Path();
    private final int radius;
    private final int notch;
    private View perforation;
    private View logo;
    private View banner;
    private View thumbnail;
    private int foreground;
    private int label;

    TicketView(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setWillNotDraw(false);
        radius = UiKit.dp(ctx, 18);
        notch = UiKit.dp(ctx, 10);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(UiKit.dp(ctx, 1));
        dashes.setStyle(Paint.Style.STROKE);
        dashes.setStrokeWidth(UiKit.dp(ctx, 2));
        dashes.setPathEffect(new DashPathEffect(new float[]{UiKit.dp(ctx, 6), UiKit.dp(ctx, 5)}, 0));
        int side = UiKit.dp(ctx, 20);
        setPaddingRelative(side, UiKit.dp(ctx, 12), side, UiKit.dp(ctx, 14));
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        setClipToOutline(true);
    }

    void setColors(Integer background, Integer foregroundColor, Integer labelColor) {
        int bg = background == null ? DEFAULT_BACKGROUND : background | 0xFF000000;
        boolean dark = PassModel.isDarkColor(bg);
        foreground = UiKit.ensureReadableText(foregroundColor != null ? foregroundColor : Color.WHITE, bg);
        label = UiKit.ensureReadableText(labelColor != null ? labelColor
                : UiKit.blendColor(foreground, bg, 0.15f), bg);
        fill.setColor(bg);
        // Keeps cards of the same colour apart where they overlap.
        edge.setColor(UiKit.blendColor(bg, dark ? Color.WHITE : Color.BLACK, dark ? 0.3f : 0.16f));
        dashes.setColor(foreground);
        dashes.setAlpha(90);
        invalidate();
    }

    int foreground() { return foreground; }

    int label() { return label; }

    /** Issuer and title. {@code note} is short, at the end of the first line, and may be null. */
    LinearLayout addHead(String issuer, String note, String title, int titleLines) {
        Context ctx = getContext();
        LinearLayout head = new LinearLayout(ctx);
        head.setGravity(Gravity.TOP);
        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(VERTICAL);
        LinearLayout first = new LinearLayout(ctx);
        TextView by = UiKit.text(ctx, issuer, 14f, label, false);
        singleLine(by);
        first.addView(by, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        if (note != null) {
            TextView end = UiKit.text(ctx, note, 14f, label, false);
            LayoutParams lp = UiKit.lpWrapEndMargin(0);
            lp.setMarginStart(UiKit.dp(ctx, 10));
            first.addView(end, lp);
        }
        texts.addView(first);
        TextView name = UiKit.text(ctx, title, 21f, foreground, true);
        name.setMaxLines(titleLines);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        head.addView(texts, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        addView(head, UiKit.lpMatchWrap(0));
        return head;
    }

    void addFields(List<PassModel.PassField> fields, int valueLines) {
        if (fields.isEmpty()) return;
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        for (PassModel.PassField f : fields) {
            LinearLayout column = new LinearLayout(ctx);
            column.setOrientation(VERTICAL);
            TextView name = UiKit.text(ctx, f.label, 13f, label, false);
            singleLine(name);
            column.addView(name);
            TextView value = UiKit.medium(ctx, f.value, 16f, foreground);
            value.setMaxLines(valueLines);
            value.setEllipsize(TextUtils.TruncateAt.END);
            column.addView(value);
            LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
            if (row.getChildCount() > 0) lp.setMarginStart(UiKit.dp(ctx, 12));
            row.addView(column, lp);
        }
        LayoutParams lp = UiKit.lpMatchWrap(0);
        lp.topMargin = UiKit.dp(ctx, 10);
        addView(row, lp);
    }

    /** Banner and thumbnail are direct children without margins. Any of them may be gone. */
    void setImages(View logo, View banner, View thumbnail) {
        this.logo = logo;
        this.banner = banner;
        this.thumbnail = thumbnail;
    }

    /**
     * 0 looks as if there were no images, 1 shows them. The banner unfolds and pushes down what is
     * below it. Needs no layout pass, because a transition holds those back.
     */
    void showImages(float shown) {
        if (logo == null) return;
        logo.setAlpha(shown);
        thumbnail.setAlpha(shown);
        if (banner.getVisibility() == GONE) return;
        int folded = Math.round(banner.getHeight() * (1f - shown));
        banner.setClipBounds(folded == 0 ? null
                : new Rect(0, 0, banner.getWidth(), banner.getHeight() - folded));
        for (int i = indexOfChild(banner) + 1; i < getChildCount(); i++) getChildAt(i).setTranslationY(-folded);
        invalidate(); // The perforation is drawn here.
    }

    void addPerforation() {
        perforation = new View(getContext());
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, notch * 2);
        lp.topMargin = lp.bottomMargin = UiKit.dp(getContext(), 8);
        addView(perforation, lp);
    }

    private static void singleLine(TextView view) {
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }

    /** While the card grows it is lower than its content, which must be cut off then, not squeezed. */
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) {
            setMeasuredDimension(getMeasuredWidth(), MeasureSpec.getSize(heightSpec));
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        float inset = edge.getStrokeWidth() / 2;
        shape.rewind();
        shape.addRoundRect(inset, inset, getWidth() - inset, getHeight() - inset, radius, radius, Path.Direction.CW);
        float y = perforation == null ? -1 : (perforation.getTop() + perforation.getBottom()) / 2f + perforation.getTranslationY();
        // The card also has this size while it is still growing.
        if (y > 0 && y + notch < getHeight() - radius) {
            notches.rewind();
            notches.addCircle(0, y, notch, Path.Direction.CW);
            notches.addCircle(getWidth(), y, notch, Path.Direction.CW);
            shape.op(notches, Path.Op.DIFFERENCE);
        } else {
            y = -1;
        }
        canvas.drawPath(shape, fill);
        canvas.drawPath(shape, edge);
        if (y > 0) canvas.drawLine(notch * 1.8f, y, getWidth() - notch * 1.8f, y, dashes);
    }
}
