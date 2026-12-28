package dev.alessioc42.passcatcher;

import java.io.IOException;

/**
 * Typed, non-sensitive domain exceptions so PassImportService never classifies errors
 * via fragile exception-message substring matching.
 */
public final class PassExceptions {
    private PassExceptions() {}

    public static final class PassHttpException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int statusCode;
        public final String safeHost;

        public PassHttpException(int statusCode, String safeHost) {
            super("HTTP " + statusCode);
            this.statusCode = statusCode;
            this.safeHost = safeHost == null ? "unknown" : safeHost;
        }
    }

    public static final class PassArchiveException extends IOException {
        private static final long serialVersionUID = 1L;

        public PassArchiveException(String message) {
            super(message);
        }

        public PassArchiveException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class PassValidationException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        public final PassImportService.PassError errorCode;
        public final String safeDetail;

        public PassValidationException(PassImportService.PassError errorCode, String safeDetail, String message) {
            super(message);
            this.errorCode = errorCode;
            this.safeDetail = safeDetail;
        }
    }
}
