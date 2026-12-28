package dev.alessioc42.passcatcher;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Zero-dependency UI kit with system Light/Dark color resolution, WCAG 2.1 contrast checking,
 * RTL-safe helpers, native Button semantics (48dp touch targets), and edge-to-edge WindowInsets.
 */
final class UiKit {
    private UiKit() {}

    static int color(Context ctx, int colorRes) {
        return ctx.getColor(colorRes);
    }

    static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    static GradientDrawable roundRect(int fillColor, int radiusPx, int strokeColor, int strokeWidthPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) {
            d.setStroke(strokeWidthPx, strokeColor);
        }
        return d;
    }

    static Drawable buttonBg(Context ctx, int fillColor) {
        int r = dp(ctx, 10);
        int border = color(ctx, R.color.pc_border);
        int pressed = blendColor(fillColor, PassModel.isDarkColor(fillColor) ? Color.WHITE : Color.BLACK, 0.14f);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, roundRect(pressed, r, border, dp(ctx, 1)));
        sld.addState(new int[]{android.R.attr.state_focused}, roundRect(fillColor, r, color(ctx, R.color.pc_accent), dp(ctx, 2)));
        sld.addState(new int[]{-android.R.attr.state_enabled}, roundRect(blendColor(fillColor, Color.GRAY, 0.45f), r, 0, 0));
        sld.addState(new int[]{}, roundRect(fillColor, r, 0, 0));
        return sld;
    }

    static TextView text(Context ctx, String content, float sp, int textColor, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(content);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(textColor);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    static TextView pill(Context ctx, String label, int bgColor, int textColor) {
        TextView tv = text(ctx, label, 11f, textColor, true);
        tv.setBackground(roundRect(bgColor, dp(ctx, 999), 0, 0));
        tv.setPaddingRelative(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        return tv;
    }

    /**
     * Native Button with TalkBack button role, focus ring, and guaranteed 48dp minimum touch target.
     */
    static Button button(Context ctx, String label, int bgColor, int textColor) {
        Button btn = new Button(ctx, null, 0);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setTextColor(textColor);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setIncludeFontPadding(false);
        btn.setBackground(buttonBg(ctx, bgColor));
        int minTouch = dp(ctx, 48);
        btn.setMinHeight(minTouch);
        btn.setMinimumHeight(minTouch);
        btn.setMinWidth(minTouch);
        btn.setMinimumWidth(minTouch);
        btn.setPaddingRelative(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        btn.setFocusable(true);
        btn.setClickable(true);
        return btn;
    }

    static Drawable tintedIcon(Context ctx, int iconRes, int tintColor, int sizeDp) {
        Drawable d = ctx.getDrawable(iconRes);
        if (d == null) return null;
        d = d.mutate();
        d.setTint(tintColor);
        int size = dp(ctx, sizeDp);
        d.setBounds(0, 0, size, size);
        return d;
    }

    /**
     * Renders a leading vector icon centered together with the button label while preserving
     * native Button semantics and clean TalkBack labeling.
     */
    static void setButtonIconLabel(Button btn, int iconRes, int tintColor, String label) {
        Drawable icon = tintedIcon(btn.getContext(), iconRes, tintColor, 18);
        if (icon == null) {
            btn.setText(label);
            btn.setContentDescription(null);
            return;
        }
        SpannableStringBuilder ssb = new SpannableStringBuilder("\uFFFC  ");
        ssb.setSpan(new ImageSpan(icon) {
            // ImageSpan normally reserves the whole icon above the baseline. Measure
            // around the same font center used for drawing so the line stays centered.
            @Override
            public int getSize(android.graphics.Paint paint, CharSequence text, int start, int end,
                               android.graphics.Paint.FontMetricsInt fm) {
                if (fm != null) {
                    paint.getFontMetricsInt(fm);
                    int center = (fm.ascent + fm.descent) / 2;
                    int height = icon.getBounds().height();
                    fm.ascent = Math.min(fm.ascent, center - height / 2);
                    fm.descent = Math.max(fm.descent, center + (height + 1) / 2);
                    fm.top = Math.min(fm.top, fm.ascent);
                    fm.bottom = Math.max(fm.bottom, fm.descent);
                }
                return icon.getBounds().width();
            }

            @Override
            public void draw(android.graphics.Canvas canvas, CharSequence text, int start, int end,
                             float x, int top, int y, int bottom, android.graphics.Paint paint) {
                Drawable d = getDrawable();
                android.graphics.Paint.FontMetricsInt fm = paint.getFontMetricsInt();
                int textCenter = y + (fm.ascent + fm.descent) / 2;
                int transY = textCenter - d.getBounds().height() / 2;
                canvas.save();
                canvas.translate(x, transY);
                d.draw(canvas);
                canvas.restore();
            }
        }, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.append(label);
        btn.setText(ssb);
        btn.setContentDescription(label);
    }

    static LinearLayout card(Context ctx, int fillColor, int borderColor) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(roundRect(fillColor, dp(ctx, 14), borderColor, dp(ctx, 1)));
        int p = dp(ctx, 14);
        ll.setPaddingRelative(p, p, p, p);
        return ll;
    }

    static LinearLayout.LayoutParams lpMatchWrap(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottomMarginPx;
        return lp;
    }

    static LinearLayout.LayoutParams lpWrapEndMargin(int endMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(endMarginPx);
        return lp;
    }

    static void applySystemBarPadding(View target, int baseStart, int baseTop, int baseEnd, int baseBottom) {
        target.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            int left;
            int right;
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            top = bars.top;
            bottom = Math.max(bars.bottom, ime.bottom);
            left = bars.left;
            right = bars.right;
            boolean rtl = v.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            int padLeft = (rtl ? baseEnd : baseStart) + left;
            int padRight = (rtl ? baseStart : baseEnd) + right;
            v.setPadding(padLeft, baseTop + top, padRight, baseBottom + bottom);
            return insets;
        });
        if (target.isAttachedToWindow()) {
            target.requestApplyInsets();
        } else {
            target.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    v.requestApplyInsets();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {}
            });
        }
    }

    /**
     * Centralizes FLAG_SECURE configuration across every activity and sensitive dialog window.
     */
    static void applyScreenPrivacy(Window window, boolean enabled) {
        if (window == null) return;
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    static void applyScreenPrivacy(Dialog dialog, boolean enabled) {
        if (dialog != null) {
            applyScreenPrivacy(dialog.getWindow(), enabled);
        }
    }

    /**
     * Enforces WCAG 2.1 AA contrast ratio (>= 4.5:1) against issuer-defined pass backgrounds.
     * Uses pure white (#FFFFFF) vs pure black (#000000) fallback via PassModel.ensureReadableText.
     */
    static int ensureReadableText(int desired, int background) {
        return PassModel.ensureReadableText(desired, background);
    }

    private static int blendColor(int base, int overlay, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(((base >> 16) & 0xFF) * inv + ((overlay >> 16) & 0xFF) * ratio);
        int g = Math.round(((base >> 8) & 0xFF) * inv + ((overlay >> 8) & 0xFF) * ratio);
        int b = Math.round((base & 0xFF) * inv + (overlay & 0xFF) * ratio);
        return (0xFF << 24) | (r << 16) | (g << 8) | b;
    }
}
