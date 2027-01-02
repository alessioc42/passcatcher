package dev.alessioc42.passcatcher;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Coordinates asynchronous persistence and network operations for PassDetailActivity
 * (loading with typed recovery states, lazy raw JSON, shared bundle source, hero image fetch,
 * Apple Web Service polling, re-fetch, and verified deletion).
 */
final class PassDetailCoordinator {
    interface LoadCallback {
        void onLoaded(PassStore.LoadResult result, List<PassModel.Summary> bundleMembers,
                      boolean hasHero, WalletUrlParser.UrlKind sourceKind);
    }

    interface StringCallback {
        void onResult(String value);
    }

    interface OutcomeCallback {
        void onOutcome(PassImportService.Outcome outcome);
    }

    interface BooleanCallback {
        void onResult(boolean ok);
    }

    private final PassCatcherApp app;
    private volatile boolean destroyed;

    PassDetailCoordinator(PassCatcherApp app) {
        this.app = app;
    }

    void destroy() {
        destroyed = true;
    }

    void loadPass(String passId, LoadCallback callback) {
        app.getIoExecutor().execute(() -> {
            PassStore.LoadResult res = app.getStore().loadDetailed(passId, false);
            List<PassModel.Summary> members = null;
            if (res.status == PassStore.LoadResult.Status.FOUND
                    && res.pass != null
                    && res.pass.bundleId != null
                    && res.pass.bundleSize > 1) {
                members = app.getStore().listBundleMembers(res.pass.bundleId);
            }
            boolean hasHero = res.pass != null && app.getStore().hasImage(passId, "hero.png");
            String source = app.getStore().sourceFor(res.pass);
            WalletUrlParser.UrlKind sourceKind = source == null ? null : WalletUrlParser.classify(source);
            final List<PassModel.Summary> finalMembers = members;
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onLoaded(res, finalMembers, hasHero, sourceKind);
            });
        });
    }

    /** @param wanted is asked on a background thread */
    void loadImages(String passId, BooleanSupplier wanted, Consumer<PassImageLoader.Images> callback) {
        app.getImageExecutor().execute(() -> {
            PassImageLoader.Images images =
                    PassImageLoader.load(app.getStore(), passId, () -> !destroyed && wanted.getAsBoolean());
            app.getMainHandler().post(() -> {
                if (!destroyed && wanted.getAsBoolean()) callback.accept(images);
            });
        });
    }

    void loadRawJson(String passId, StringCallback callback) {
        app.getIoExecutor().execute(() -> {
            String raw = app.getStore().loadRawJson(passId);
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onResult(raw);
            });
        });
    }

    void loadBundleSource(String bundleId, StringCallback callback) {
        app.getIoExecutor().execute(() -> {
            String src = app.getStore().loadBundleSource(bundleId);
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onResult(src);
            });
        });
    }

    void fetchHeroImage(PassModel pass, BooleanCallback callback) {
        final String pid = pass.id;
        final long expectedRev = pass.revision;
        final String heroUrl = pass.heroImageUrl;
        app.getImageExecutor().execute(() -> {
            boolean ok = false;
            try {
                byte[] bytes = PassFetcher.fetchImage(heroUrl);
                app.getStore().saveImageIfRevisionMatches(pid, expectedRev, "hero.png", bytes);
                ok = true;
            } catch (Exception ignored) {
                ok = false;
            }
            final boolean finalOk = ok;
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onResult(finalOk);
            });
        });
    }

    void pollApplePass(PassModel pass, String target, OutcomeCallback callback) {
        app.getIoExecutor().execute(() -> {
            PassImportService.Outcome out = app.getImportService().pollApplePass(pass, System.currentTimeMillis(), target);
            if (out.kind == PassImportService.Outcome.Kind.SAVED) {
                app.markListDirty();
            }
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onOutcome(out);
            });
        });
    }

    void refetchPass(PassModel pass, String target, OutcomeCallback callback) {
        app.getIoExecutor().execute(() -> {
            PassImportService.Outcome out = app.getImportService().refetchPass(pass, System.currentTimeMillis(), target);
            if (out.kind == PassImportService.Outcome.Kind.SAVED) {
                app.markListDirty();
            }
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onOutcome(out);
            });
        });
    }

    void deletePassVerified(String passId, BooleanCallback callback) {
        app.getIoExecutor().execute(() -> {
            boolean deleted = app.getStore().delete(passId);
            if (deleted) {
                app.markListDirty();
            }
            app.getMainHandler().post(() -> {
                if (!destroyed) callback.onResult(deleted);
            });
        });
    }
}
