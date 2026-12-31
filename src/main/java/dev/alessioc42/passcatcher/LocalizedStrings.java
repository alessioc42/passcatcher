package dev.alessioc42.passcatcher;

import android.content.Context;

/**
 * Maps typed PassImportService errors, confirmations, and storage statuses to localized,
 * non-sensitive Android string resources (never exposing raw exception text or URI secrets).
 */
final class LocalizedStrings {
    private LocalizedStrings() {}

    static String formatOutcomeError(Context ctx, PassImportService.Outcome outcome) {
        if (outcome == null) return ctx.getString(R.string.err_unexpected);
        String base = formatError(ctx, outcome.errorCode, outcome.errorDetail);
        if (outcome.errorCode == PassImportService.PassError.NETWORK_ERROR) {
            return base + "\n\n" + ctx.getString(R.string.error_network_hint);
        }
        return base;
    }

    static String formatError(Context ctx, PassImportService.PassError code, String detail) {
        if (code == null) return ctx.getString(R.string.err_unexpected);
        String safe = (detail == null || detail.isEmpty()) ? "?" : detail;
        switch (code) {
            case NO_VALID_URL:
                return ctx.getString(R.string.err_no_valid_url);
            case UNSUPPORTED_URL:
                return ctx.getString(R.string.err_unsupported_url);
            case ARCHIVE_READ_FAILED:
                return ctx.getString(R.string.err_archive_read);
            case JWT_DECODE_FAILED:
                return ctx.getString(R.string.err_jwt_decode);
            case JWT_TOO_MANY_OBJECTS:
                return ctx.getString(R.string.err_jwt_too_many);
            case NETWORK_ERROR:
                return ctx.getString(R.string.err_network);
            case HTTP_ERROR:
                return ctx.getString(R.string.err_http, safe);
            case NON_PASS_CONTENT:
                return ctx.getString(R.string.err_non_pass, safe);
            case IDENTITY_MISSING:
                return ctx.getString(R.string.err_identity_missing);
            case IDENTITY_MISMATCH:
                return ctx.getString(R.string.err_identity_mismatch);
            case AMBIGUOUS_IDENTITY:
                return ctx.getString(R.string.err_identity_ambiguous);
            case CONFLICT_CONCURRENT:
                return ctx.getString(R.string.err_conflict);
            case STORAGE_ERROR:
                return ctx.getString(R.string.err_storage);
            case NO_SOURCE_URL:
                return ctx.getString(R.string.err_no_source_url);
            case FILE_OPEN_FAILED:
                return ctx.getString(R.string.err_file_open);
            case FILE_TOO_LARGE:
                return ctx.getString(R.string.err_file_too_large);
            case PRIVATE_PATH_BLOCKED:
                return ctx.getString(R.string.err_private_path);
            default:
                return ctx.getString(R.string.err_unexpected);
        }
    }

    static String confirmationTitle(Context ctx, PassImportService.ConfirmationKind kind) {
        if (kind == null) return ctx.getString(R.string.confirm_host_title);
        switch (kind) {
            case HTML_LANDING_PKPASS:
                return ctx.getString(R.string.confirm_html_title);
            case CROSS_ORIGIN_REDIRECT:
                return ctx.getString(R.string.confirm_redirect_title);
            default:
                return ctx.getString(R.string.confirm_host_title);
        }
    }

    static String confirmationMessage(Context ctx, PassImportService.ConfirmationKind kind, String redactedUrl) {
        String url = redactedUrl == null ? "" : redactedUrl;
        if (kind == null) return ctx.getString(R.string.confirm_host_msg, url);
        switch (kind) {
            case HTML_LANDING_PKPASS:
                return ctx.getString(R.string.confirm_html_msg, url);
            case CROSS_ORIGIN_REDIRECT:
                return ctx.getString(R.string.confirm_redirect_msg, url);
            default:
                return ctx.getString(R.string.confirm_host_msg, url);
        }
    }

    static String source(Context ctx, PassModel.SourceType type) {
        switch (type) {
            case LOCAL_PKPASS: return ctx.getString(R.string.src_local_pkpass);
            case LOCAL_ESPASS: return ctx.getString(R.string.src_local_espass);
            case RAW_URL: return ctx.getString(R.string.src_raw_url);
            case SAMSUNG_WALLET_ENCRYPTED: return ctx.getString(R.string.src_samsung_wallet_encrypted);
            case HUAWEI_WALLET_ENCRYPTED: return ctx.getString(R.string.src_huawei_wallet_encrypted);
            case APPLE_ORDER: return ctx.getString(R.string.src_apple_order);
            default: return type.label;
        }
    }

    /** The first line of a card. Some Google passes only name the service account that signed them. */
    static String issuer(Context ctx, String organization, String subtitle, PassModel.SourceType source) {
        if (organization != null && !organization.isEmpty() && !organization.contains("@")) return organization;
        if (subtitle != null && !subtitle.isEmpty() && !subtitle.contains("@")) return subtitle;
        return source(ctx, source);
    }

    static String localizeSection(Context ctx, String section) {
        if (section == null) return ctx.getString(R.string.sec_details);
        switch (section) {
            case "Header": return ctx.getString(R.string.sec_header);
            case "Primary": return ctx.getString(R.string.sec_primary);
            case "Secondary": return ctx.getString(R.string.sec_secondary);
            case "Auxiliary": return ctx.getString(R.string.sec_auxiliary);
            case "Back Fields": return ctx.getString(R.string.sec_back_fields);
            case "Semantics": return ctx.getString(R.string.sec_semantics);
            case "Metadata": return ctx.getString(R.string.sec_metadata);
            case "Location": return ctx.getString(R.string.sec_location);
            case "Details": return ctx.getString(R.string.sec_details);
            case "Order": return ctx.getString(R.string.sec_order);
            case "Media": return ctx.getString(R.string.sec_media);
            case "Barcode": return ctx.getString(R.string.sec_barcode);
            case "JWT": return ctx.getString(R.string.sec_extra_0);
            case "Samsung ATW": return ctx.getString(R.string.sec_extra_1);
            case "Encryption": return ctx.getString(R.string.sec_extra_2);
            case "JWE Header (Unverified)": return ctx.getString(R.string.sec_extra_3);
            case "NFC (Apple VAS)": return ctx.getString(R.string.sec_extra_4);
            default: return section;
        }
    }

    static String recoveryMessage(Context ctx, PassStore.LoadResult.Status status) {
        if (status == PassStore.LoadResult.Status.UNREADABLE_DECRYPT) {
            return ctx.getString(R.string.recovery_detail_decrypt);
        }
        if (status == PassStore.LoadResult.Status.CORRUPTED) {
            return ctx.getString(R.string.recovery_detail_corrupted);
        }
        return ctx.getString(R.string.recovery_detail_io);
    }

    static String tutuIneligibleReason(Context ctx, TutuPassPackager.Eligibility eligibility) {
        if (eligibility == null) return ctx.getString(R.string.tutu_ineligible_generic);
        switch (eligibility) {
            case UNSUPPORTED_LIFECYCLE:
                return ctx.getString(R.string.tutu_lifecycle_loss);
            case UNSUPPORTED_BARCODE:
                return ctx.getString(R.string.tutu_barcode_loss);
            case OVERSIZED_ORIGINAL:
                return ctx.getString(R.string.tutu_oversize);
            case PACKAGING_FAILED:
                return ctx.getString(R.string.toast_tutu_package_failed);
            case UNSUPPORTED_ROTATING:
                return ctx.getString(R.string.tutu_ineligible_rotating);
            case UNSUPPORTED_ENCRYPTED:
                return ctx.getString(R.string.tutu_ineligible_encrypted);
            case UNSUPPORTED_ORDER:
                return ctx.getString(R.string.tutu_ineligible_order);
            case UNSUPPORTED_THIN_JWT:
                return ctx.getString(R.string.tutu_ineligible_thin_jwt);
            default:
                return ctx.getString(R.string.tutu_ineligible_generic);
        }
    }
}
