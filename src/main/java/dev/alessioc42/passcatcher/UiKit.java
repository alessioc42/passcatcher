package dev.alessioc42.passcatcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Zero-dependency UI kit with system Light/Dark color resolution, WCAG 2.1 contrast checking,
 * RTL-safe helpers, native Button semantics (48dp touch targets), and edge-to-edge WindowInsets.
 */
final class UiKit {
    private UiKit() {}

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final TimeInterpolator EASE = new PathInterpolator(0.2f, 0f, 0f, 1f);
    /** Overshoots once by a few percent and settles. */
    static final TimeInterpolator SPRING = t -> t >= 1f ? 1f
            : (float) (1 - Math.exp(-7 * t) * (Math.cos(9 * t) + 7d / 9d * Math.sin(9 * t)));

    /** Side space that keeps the content at a readable width on tablets and in landscape. */
    static int sideMargin(Context ctx) {
        return dp(ctx, Math.max(12, (ctx.getResources().getConfiguration().screenWidthDp - 600) / 2));
    }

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
        int r = dp(ctx, 14);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},
                roundRect(fillColor, r, color(ctx, R.color.pc_text), dp(ctx, 2)));
        states.addState(new int[]{}, roundRect(fillColor, r, 0, 0));
        return new RippleDrawable(rippleColor(PassModel.isDarkColor(fillColor)), states, null);
    }

    static ColorStateList rippleColor(boolean onDark) {
        return ColorStateList.valueOf(onDark ? 0x38FFFFFF : 0x24000000);
    }

    /** Touch and keyboard feedback for a whole row. The row keeps its own background. */
    static Drawable rowFeedback(Context ctx, int radiusPx, int ringColor, boolean onDark) {
        StateListDrawable ring = new StateListDrawable();
        GradientDrawable outline = roundRect(Color.TRANSPARENT, radiusPx, ringColor, dp(ctx, 3));
        ring.addState(new int[]{android.R.attr.state_focused}, outline);
        ring.addState(new int[]{android.R.attr.state_selected}, outline);
        ring.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return new RippleDrawable(rippleColor(onDark), ring, roundRect(Color.WHITE, radiusPx, 0, 0));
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

    static TextView medium(Context ctx, String content, float sp, int textColor) {
        TextView tv = text(ctx, content, sp, textColor, false);
        tv.setTypeface(MEDIUM);
        return tv;
    }

    static TextView pill(Context ctx, String label, int bgColor, int textColor) {
        TextView tv = medium(ctx, label, 13f, textColor);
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
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        btn.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{blendColor(textColor, bgColor, 0.5f), textColor}));
        btn.setTypeface(MEDIUM);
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

    static ImageButton iconButton(Context ctx, int iconRes, int tintColor, String contentDesc) {
        ImageButton btn = new ImageButton(ctx);
        btn.setImageResource(iconRes);
        btn.setImageTintList(ColorStateList.valueOf(tintColor));
        btn.setContentDescription(contentDesc);
        btn.setTooltipText(contentDesc);
        btn.setScaleType(ImageView.ScaleType.CENTER);
        TypedValue ripple = new TypedValue();
        ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        btn.setBackgroundResource(ripple.resourceId);
        int touch = dp(ctx, 48);
        btn.setLayoutParams(new LinearLayout.LayoutParams(touch, touch));
        return btn;
    }

    static ImageView icon(Context ctx, int iconRes, int tintColor, int sizeDp) {
        ImageView view = new ImageView(ctx);
        view.setImageResource(iconRes);
        view.setImageTintList(ColorStateList.valueOf(tintColor));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp)));
        return view;
    }

    /** App icons come in the launcher's shape, which can be a plain square. */
    static ImageView appIcon(Context ctx, Drawable icon, int radiusDp) {
        ImageView view = new ImageView(ctx);
        view.setImageDrawable(icon);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(ctx, radiusDp));
            }
        });
        view.setClipToOutline(true);
        return view;
    }

    /** Announces a clickable layout as a button and its folded part as open or closed. */
    static void asButton(View view) {
        view.setClickable(true);
        view.setFocusable(true);
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(
                    View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    static void setExpanded(View button, boolean expanded) {
        button.setStateDescription(button.getContext().getString(
                expanded ? R.string.a11y_expanded : R.string.a11y_collapsed));
    }

    /** Unfolds or folds a view by its height. Instant if the system has animations turned off. */
    static void expand(View view, boolean open) {
        Object running = view.getTag();
        if (running instanceof ValueAnimator) ((ValueAnimator) running).cancel();
        boolean visible = view.getVisibility() == View.VISIBLE;
        int from = visible ? view.getHeight() : 0;
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        View parent = (View) view.getParent();
        if (!ValueAnimator.areAnimatorsEnabled() || parent == null || parent.getWidth() == 0 || !parent.isShown()) {
            view.setVisibility(open ? View.VISIBLE : View.GONE);
            view.requestLayout();
            return;
        }
        int to = 0;
        if (open) {
            view.setVisibility(View.VISIBLE);
            int width = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            to = view.getMeasuredHeight();
        }
        animateHeight(view, from, to, () -> view.setVisibility(open ? View.VISIBLE : View.GONE));
    }

    static void animateHeight(View view, int from, int to, Runnable done) {
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        // Never 0: LinearLayout measures a child with a weight and no height at its full height.
        ValueAnimator animator = ValueAnimator.ofInt(Math.max(1, from), Math.max(1, to));
        animator.setDuration(280);
        animator.setInterpolator(EASE);
        animator.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            view.requestLayout();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override public void onAnimationCancel(Animator a) { cancelled = true; }
            @Override public void onAnimationEnd(Animator a) {
                view.setTag(null);
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                if (!cancelled && done != null) done.run();
                view.requestLayout();
            }
        });
        lp.height = Math.max(1, from);
        view.requestLayout();
        view.setTag(animator);
        animator.start();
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

    static LinearLayout card(Context ctx, int fillColor) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(roundRect(fillColor, dp(ctx, 16), 0, 0));
        int p = dp(ctx, 16);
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

    static int blendColor(int base, int overlay, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(((base >> 16) & 0xFF) * inv + ((overlay >> 16) & 0xFF) * ratio);
        int g = Math.round(((base >> 8) & 0xFF) * inv + ((overlay >> 8) & 0xFF) * ratio);
        int b = Math.round((base & 0xFF) * inv + (overlay & 0xFF) * ratio);
        return (0xFF << 24) | (r << 16) | (g << 8) | b;
    }
}
