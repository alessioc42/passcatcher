package dev.alessioc42.passcatcher;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Bottom sheet for receiving passes from the browser companion: address and pairing code, paired
 * browsers, and the confirmation of a received pass. Shows what {@link CompanionReceiver} reports.
 */
final class CompanionSheet {
    /** A pass can appear just as the user taps something else. Ignore that tap. */
    private static final long TAP_GUARD_MILLIS = 700L;

    private final MainActivity activity;
    private final PassCatcherApp app;
    private final CompanionReceiver receiver;
    private final Runnable listener = this::render;
    private Dialog dialog;
    private LinearLayout content;
    private long window;
    private boolean confirming;
    private long confirmSince;

    CompanionSheet(MainActivity activity, PassCatcherApp app) {
        this.activity = activity;
        this.app = app;
        this.receiver = app.getCompanion();
    }

    void show() {
        if (dialog == null) createDialog();
        else UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        window = receiver.setListener(listener);
        render();
    }

    boolean isShowing() {
        return dialog != null && receiver.isListener(listener);
    }

    /** Whether this was the last sheet on screen. A waiting pass then belongs to this activity. */
    boolean wasLastShown() {
        return receiver.wasLastShownBy(window);
    }

    /**
     * Removes the window but leaves the receiver as it is, for example during a rotation.
     * Returns whether this sheet was in charge of the receiver, and not one in another window.
     */
    boolean detach() {
        boolean inCharge = receiver.clearListener(listener);
        confirming = false; // The guard against accidental taps starts again.
        if (dialog != null) {
            dialog.setOnDismissListener(null); // It would be called later and close the receiver.
            dialog.dismiss();
            dialog = null;
        }
        return inCharge;
    }

    @SuppressWarnings("deprecation") // setDecorFitsSystemWindows has no replacement for dialogs before Android 15.
    private void createDialog() {
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int side = UiKit.dp(activity, 20);
        content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPaddingRelative(side, UiKit.dp(activity, 20), side, UiKit.dp(activity, 20));
        // The surface reaches the edge of the screen, the content stays clear of the navigation bar.
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            // A window that wraps its content is told a bottom inset of 0, so ask the activity's window.
            android.graphics.Insets bars = activity.getWindowManager().getCurrentWindowMetrics().getWindowInsets()
                    .getInsets(WindowInsets.Type.navigationBars() | WindowInsets.Type.displayCutout());
            v.setPadding(side + bars.left, v.getPaddingTop(), side + bars.right, UiKit.dp(activity, 20) + bars.bottom);
            return insets;
        });
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        GradientDrawable background = new GradientDrawable();
        background.setColor(color(R.color.pc_surface));
        float r = UiKit.dp(activity, 28);
        background.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        scroll.setBackground(background);
        scroll.setClipToOutline(true);
        FrameLayout root = new FrameLayout(activity);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> {
            dialog = null;
            confirming = false;
            if (receiver.clearListener(listener)) receiver.close();
        });
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setDimAmount(0.52f);
            w.setDecorFitsSystemWindows(false);
            w.setNavigationBarContrastEnforced(false);
            WindowManager.LayoutParams attributes = w.getAttributes();
            attributes.setFitInsetsTypes(WindowInsets.Type.statusBars());
            w.setAttributes(attributes);
        }
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        dialog.show();
    }

    private void render() {
        if (dialog == null || activity.isFinishing() || activity.isDestroyed()) return;
        CompanionReceiver.State state = receiver.state();
        if (state.phase == CompanionReceiver.Phase.OFF || !receiver.isListener(listener)) {
            detach();
            return;
        }
        boolean isPass = state.phase == CompanionReceiver.Phase.PASS;
        boolean canImport = isPass && state.preview != null;
        if (canImport && !confirming) confirmSince = SystemClock.uptimeMillis();
        confirming = canImport;
        dialog.setCanceledOnTouchOutside(!isPass);
        Window w = dialog.getWindow();
        if (w != null) {
            if (state.phase == CompanionReceiver.Phase.LISTENING) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        content.removeAllViews();
        switch (state.phase) {
            case PASS:
                renderPass(state);
                return;
            case LOAD_FAILED:
                heading(R.string.companion_load_failed);
                body(R.string.companion_load_failed_desc);
                button(R.string.btn_retry, true, receiver::retryLoading);
                button(R.string.companion_reset, false, receiver::resetPairings);
                return;
            case NO_NETWORK:
                heading(R.string.companion_no_network);
                body(R.string.companion_no_network_desc);
                break;
            case BLOCKED:
                heading(R.string.companion_blocked);
                body(R.string.companion_blocked_desc);
                break;
            case TIMED_OUT:
                heading(R.string.companion_timed_out);
                body(R.string.companion_timed_out_desc);
                button(R.string.companion_start_again, true, receiver::startAgain);
                break;
            case LISTENING:
                renderListening(state);
                break;
            default:
                heading(R.string.companion_loading);
        }
        renderBrowsers(state);
        button(R.string.fwd_close, false, () -> dialog.dismiss());
    }

    private void renderListening(CompanionReceiver.State state) {
        boolean pairing = state.code != null;
        if (state.pairedName != null) {
            TextView done = text(activity.getString(R.string.companion_paired, state.pairedName), 14f, R.color.pc_accent_text, true, 12);
            done.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        heading(pairing ? R.string.companion_pair_title : R.string.companion_listening);
        body(pairing ? R.string.companion_pair_desc : R.string.companion_listening_desc);

        LinearLayout card = UiKit.card(activity, color(R.color.pc_bg));
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 12)));
        if (state.addresses.size() > 1) renderAddresses(card, state);
        else cardLine(card, activity.getString(R.string.companion_address), state.address, null);
        if (pairing) {
            cardLine(card, activity.getString(R.string.companion_code), state.code,
                    state.code.replace("-", "").replaceAll("(.)", "$1 ").trim());
            card.addView(UiKit.text(activity, activity.getString(R.string.companion_code_desc), 12f, color(R.color.pc_text_muted), false));
        }
        content.addView(card);

        if (!pairing) {
            if (state.canPair()) button(state.pairings.isEmpty() ? R.string.companion_pair_title : R.string.companion_add, false, receiver::startPairing);
            else body(R.string.companion_full);
        }
    }

    /** The phone listens on one address at a time. Tapping another one moves it there. */
    private void renderAddresses(LinearLayout card, CompanionReceiver.State state) {
        int muted = color(R.color.pc_text_muted);
        card.addView(UiKit.text(activity, activity.getString(R.string.companion_addresses), 12f, muted, false));
        for (CompanionNetworks.Candidate c : state.addresses) {
            boolean active = c.address.equals(state.listeningOn);
            String shown = active ? state.address : c.address.getHostAddress();
            String network = activity.getString(networkName(c.kind()));
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(UiKit.dp(activity, 48));
            TextView address = UiKit.text(activity, shown, active ? 20f : 16f, active ? color(R.color.pc_text) : muted, active);
            address.setTypeface(Typeface.MONOSPACE, active ? Typeface.BOLD : Typeface.NORMAL);
            address.setTextDirection(View.TEXT_DIRECTION_LTR);
            row.addView(address, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(UiKit.text(activity, network, 13f, muted, false), UiKit.lpWrapEndMargin(UiKit.dp(activity, 8)));
            ImageView check = UiKit.icon(activity, R.drawable.ic_check, color(R.color.pc_accent_text), 20);
            check.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            row.addView(check);
            if (active) {
                row.setContentDescription(activity.getString(R.string.companion_address_active, shown, network));
            } else {
                UiKit.asButton(row);
                row.setBackground(UiKit.rowFeedback(activity, UiKit.dp(activity, 12), color(R.color.pc_text), PassModel.isDarkColor(color(R.color.pc_bg))));
                row.setContentDescription(activity.getString(R.string.companion_address_use, shown, network));
                row.setOnClickListener(v -> receiver.choose(c.address));
            }
            card.addView(row, UiKit.lpMatchWrap(0));
        }
        card.addView(UiKit.text(activity, activity.getString(R.string.companion_addresses_desc), 12f, muted, false),
                UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
    }

    private static int networkName(CompanionNetworks.Kind kind) {
        switch (kind) {
            case WIFI: return R.string.network_wifi;
            case HOTSPOT: return R.string.network_hotspot;
            case CABLE: return R.string.network_cable;
            case USB: return R.string.network_usb;
            case BLUETOOTH: return R.string.network_bluetooth;
            case VPN: return R.string.network_vpn;
            default: return R.string.network_other;
        }
    }

    private void renderBrowsers(CompanionReceiver.State state) {
        if (state.pairings.isEmpty()) return;
        text(activity.getString(R.string.companion_browsers), 13f, R.color.pc_text_muted, true, 4);
        for (CompanionPairings.Pairing browser : state.pairings) {
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
            row.addView(UiKit.text(activity, browser.name, 15f, color(R.color.pc_text), false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button remove = UiKit.button(activity, activity.getString(R.string.companion_remove),
                    color(R.color.pc_accent_soft), color(R.color.pc_accent_text));
            remove.setContentDescription(activity.getString(R.string.companion_remove_desc, browser.name));
            remove.setOnClickListener(v -> {
                receiver.remove(browser.id);
                Toast.makeText(activity, activity.getString(R.string.companion_removed, browser.name), Toast.LENGTH_SHORT).show();
            });
            row.addView(remove);
            content.addView(row);
        }
    }

    private void renderPass(CompanionReceiver.State state) {
        heading(R.string.companion_confirm_title);
        text(activity.getString(R.string.companion_sender, state.sender), 14f, R.color.pc_text_muted, false, 12);

        LinearLayout card = UiKit.card(activity, color(R.color.pc_bg));
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 16)));
        int text = color(R.color.pc_text);
        int muted = color(R.color.pc_text_muted);
        CompanionPreview preview = state.preview;
        if (preview == null) {
            card.addView(UiKit.text(activity, activity.getString(state.unreadable
                    ? R.string.companion_unreadable : R.string.companion_reading), 15f, text, false));
        } else if (preview.link != null) {
            card.addView(UiKit.text(activity, activity.getString(R.string.companion_link), 18f, text, true));
            card.addView(UiKit.text(activity, preview.link, 14f, text, false), UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
            card.addView(UiKit.text(activity, activity.getString(R.string.companion_link_desc), 12f, muted, false));
        } else {
            card.addView(UiKit.text(activity, preview.title != null ? preview.title : preview.type, 18f, text, true),
                    UiKit.lpMatchWrap(UiKit.dp(activity, 6)));
            if (preview.count > 1) {
                card.addView(UiKit.text(activity, activity.getResources().getQuantityString(
                        R.plurals.companion_count, preview.count, preview.count), 14f, text, false));
            }
            if (preview.issuer != null) {
                card.addView(UiKit.text(activity, activity.getString(R.string.companion_issuer, preview.issuer), 15f, text, false),
                        UiKit.lpMatchWrap(UiKit.dp(activity, 4)));
                card.addView(UiKit.text(activity, activity.getString(R.string.companion_issuer_note), 12f, muted, false));
            }
        }
        content.addView(card);

        if (preview != null) {
            Button accept = button(R.string.companion_import, true, () -> {
                if (SystemClock.uptimeMillis() - confirmSince < TAP_GUARD_MILLIS) return;
                app.showImportsIn(activity);
                boolean started = receiver.accept(preview, pass -> app.enqueueIfIdle(PassCatcherApp.ImportRequest.fromCompanion(pass)));
                if (started) detach(); // Before the import shows its own dialogs.
                else if (receiver.state().phase == CompanionReceiver.Phase.PASS) Toast.makeText(activity, R.string.companion_import_busy, Toast.LENGTH_LONG).show();
            });
            accept.setFilterTouchesWhenObscured(true);
        }
        Button decline = button(state.unreadable ? R.string.fwd_close : R.string.companion_decline, false, receiver::decline);
        decline.requestFocus();
    }

    private void cardLine(LinearLayout card, String label, String value, String spoken) {
        card.addView(UiKit.text(activity, label, 12f, color(R.color.pc_text_muted), false));
        TextView v = UiKit.text(activity, value, 20f, color(R.color.pc_text), true);
        v.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        v.setTextDirection(View.TEXT_DIRECTION_LTR);
        if (spoken != null) v.setContentDescription(spoken);
        card.addView(v, UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
    }

    private void heading(int textRes) {
        TextView title = text(activity.getString(textRes), 19f, R.color.pc_text, true, 6);
        title.setAccessibilityHeading(true);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    private void body(int textRes) {
        text(activity.getString(textRes), 14f, R.color.pc_text_muted, false, 14);
    }

    private TextView text(String value, float size, int colorRes, boolean bold, int marginDp) {
        TextView v = UiKit.text(activity, value, size, color(colorRes), bold);
        content.addView(v, UiKit.lpMatchWrap(UiKit.dp(activity, marginDp)));
        return v;
    }

    private Button button(int textRes, boolean primary, Runnable action) {
        return button(activity.getString(textRes), primary, action);
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button b = UiKit.button(activity, label, color(primary ? R.color.pc_accent : R.color.pc_accent_soft),
                color(primary ? R.color.pc_on_accent : R.color.pc_accent_text));
        b.setOnClickListener(v -> action.run());
        content.addView(b, UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
        return b;
    }

    private int color(int res) {
        return UiKit.color(activity, res);
    }
}
