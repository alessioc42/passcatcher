package dev.alessioc42.passcatcher;

import java.io.IOException;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Decides when the phone listens. It does so only while the user looks at the receive sheet, for at
 * most five minutes, and holds at most one received pass, in memory, until the user decides.
 *
 * The wanted state is kept under the lock. {@link #reconcile()} runs on a single worker thread and
 * makes the server match it, so repeated or late calls are harmless.
 */
class CompanionReceiver implements CompanionProtocol.Host {
    static final int PREFERRED_PORT = 47837;
    static final long WINDOW_MILLIS = 5 * 60_000L;
    private static final long CHECK_MILLIS = 2_000L;

    interface Scheduler {
        void schedule(Runnable task, long delayMillis);
    }

    enum Phase { OFF, LOADING, LOAD_FAILED, NO_NETWORK, BLOCKED, LISTENING, TIMED_OUT, PASS }

    /** Immutable picture for the UI. */
    static final class State {
        final Phase phase;
        /** What to type into the browser. Only while LISTENING. */
        final String address;
        /** All addresses to choose from, in a stable order. Only while LISTENING. */
        final List<CompanionNetworks.Candidate> addresses;
        final InetAddress listeningOn;
        /** Grouped code, or null if no pairing is in progress. */
        final String code;
        final List<CompanionPairings.Pairing> pairings;
        /** Name of a browser that was paired since the sheet was opened. */
        final String pairedName;
        final String sender;
        /** Null while a received pass is being read. */
        final CompanionPreview preview;
        final boolean unreadable;

        private State(Phase phase, String address, List<CompanionNetworks.Candidate> addresses,
                      InetAddress listeningOn, String code,
                      List<CompanionPairings.Pairing> pairings, String pairedName,
                      String sender, CompanionPreview preview, boolean unreadable) {
            this.phase = phase;
            this.address = address;
            this.addresses = addresses;
            this.listeningOn = listeningOn;
            this.code = code;
            this.pairings = pairings;
            this.pairedName = pairedName;
            this.sender = sender;
            this.preview = preview;
            this.unreadable = unreadable;
        }

        boolean canPair() {
            return pairings.size() < CompanionPairings.MAX_PAIRINGS;
        }

        private boolean sameAs(State o) {
            return o != null && phase == o.phase && String.valueOf(address).equals(String.valueOf(o.address))
                    && describe(addresses).equals(describe(o.addresses))
                    && String.valueOf(code).equals(String.valueOf(o.code)) && pairings == o.pairings
                    && String.valueOf(pairedName).equals(String.valueOf(o.pairedName))
                    && preview == o.preview && unreadable == o.unreadable;
        }

        private static String describe(List<CompanionNetworks.Candidate> list) {
            StringBuilder out = new StringBuilder();
            for (CompanionNetworks.Candidate c : list) out.append(c.address.getHostAddress()).append(' ');
            return out.toString();
        }
    }

    private final CompanionPairings pairings;
    private final Supplier<String> phoneName;
    private final Supplier<List<CompanionNetworks.Candidate>> networks;
    private final Executor worker;
    private final Scheduler main;
    private final LongSupplier clock;
    private final CompanionProtocol protocol;

    // Worker thread only
    private CompanionHttpServer server;
    private InetAddress boundTo;

    // Guarded by this
    private Runnable listener;
    private long lastWindow;
    private boolean open;
    private boolean visible;
    private boolean loaded;
    private boolean loadFailed;
    private boolean timedOut;
    private boolean blocked;
    private long latestCheck;
    private long deadline;
    private String code;
    private byte[] boot;
    private long codeDeadline;
    private String pairedName;
    private InetAddress chosen;
    private InetAddress listeningOn;
    private int listeningPort;
    private List<CompanionNetworks.Candidate> found = Collections.emptyList();
    private CompanionProtocol.Incoming pending;
    private long pendingDeadline;
    private CompanionPreview preview;
    private boolean unreadable;
    private State published;

    /**
     * @param worker runs tasks one at a time, off the main thread
     * @param main   runs tasks on the main thread
     * @param clock  milliseconds that also count while the phone sleeps
     */
    CompanionReceiver(CompanionPairings pairings, Supplier<String> phoneName,
                      Supplier<List<CompanionNetworks.Candidate>> networks,
                      Executor worker, Scheduler main, LongSupplier clock) {
        this.pairings = pairings;
        this.phoneName = phoneName;
        this.networks = networks;
        this.worker = worker;
        this.main = main;
        this.clock = clock;
        this.protocol = new CompanionProtocol(this, clock);
    }

    // ---- Called by the UI on the main thread ----

    /**
     * The listener is called on the main thread whenever {@link #state()} may have changed. There is
     * one at a time: the app can have a window in two tasks. A replaced listener is called once more.
     * Returns a number for {@link #wasLastShownBy}, which holds no reference to the window.
     */
    synchronized long setListener(Runnable next) {
        replaceListener(next);
        return ++lastWindow;
    }

    /** Takes the sheet off the screen, in whichever window it is. */
    synchronized void hideSheet() {
        replaceListener(null);
    }

    private void replaceListener(Runnable next) {
        Runnable replaced = listener;
        listener = next;
        published = null;
        if (replaced != null && replaced != next) main.schedule(replaced, 0);
    }

    /** Whether no other window has shown the sheet since. Also true while it is hidden. */
    synchronized boolean wasLastShownBy(long window) {
        return window != 0 && lastWindow == window;
    }

    synchronized boolean isListener(Runnable candidate) {
        return candidate != null && listener == candidate;
    }

    synchronized boolean hasListener() {
        return listener != null;
    }

    /** Only has an effect, and returns true, if this listener is still the current one. */
    synchronized boolean clearListener(Runnable old) {
        if (listener != old) return false;
        listener = null;
        return true;
    }

    synchronized boolean isOpen() {
        return open;
    }

    synchronized void open() {
        if (!open) {
            open = true;
            loadFailed = false;
            pairedName = null;
            restartWindow();
            if (loaded && pairings.snapshot().isEmpty()) newCode();
        }
        visible = true;
        update();
    }

    /** The app left the screen. Stops listening but remembers the sheet and a waiting pass. */
    synchronized void pause() {
        visible = false;
        update();
    }

    /**
     * The window is being rebuilt, for example because the phone was turned. That must not end a running
     * transfer. But if no window shows the sheet soon after, nobody sees it, and listening stops.
     */
    void pauseUnlessShownAgain() {
        main.schedule(() -> {
            synchronized (this) {
                if (listener == null) pause();
            }
        }, CHECK_MILLIS);
    }

    synchronized void resume() {
        if (!open) return;
        visible = true;
        update();
    }

    /** The user closed the sheet. Forgets the code and a waiting pass. */
    synchronized void close() {
        open = false;
        visible = false;
        dropCode();
        dropPass();
        update();
    }

    synchronized void startAgain() {
        if (!open) return;
        restartWindow();
        if (loaded && pairings.snapshot().isEmpty()) newCode();
        update();
    }

    synchronized void startPairing() {
        if (!open || !loaded || pairings.snapshot().size() >= CompanionPairings.MAX_PAIRINGS) return;
        pairedName = null;
        restartWindow();
        newCode();
        update();
    }

    synchronized void choose(InetAddress address) {
        chosen = address;
        update();
    }

    synchronized void retryLoading() {
        loadFailed = false;
        restartWindow();
        update();
    }

    void resetPairings() {
        worker.execute(() -> {
            try {
                pairings.reset();
                synchronized (this) {
                    loadFailed = false;
                    restartWindow();
                }
            } catch (IOException ex) {
                synchronized (this) {
                    loadFailed = true;
                }
            }
            reconcile();
        });
    }

    void remove(String pairingId) {
        worker.execute(() -> {
            try {
                pairings.remove(pairingId);
            } catch (IOException ex) {
                synchronized (this) {
                    loaded = false;
                    loadFailed = true;
                }
            }
            protocol.reset();
            reconcile();
        });
    }

    synchronized void decline() {
        dropPass();
        restartWindow();
        update();
    }

    /** Hands the pass the user saw to the importer. If that refuses, the pass keeps waiting. */
    boolean accept(CompanionPreview shown, Predicate<CompanionProtocol.Incoming> importer) {
        CompanionProtocol.Incoming pass;
        synchronized (this) {
            if (pending == null || preview == null || preview != shown) return false;
            if (clock.getAsLong() >= pendingDeadline) {
                decline();
                return false;
            }
            pass = pending;
        }
        if (!importer.test(pass)) return false;
        close();
        return true;
    }

    synchronized State state() {
        boolean listening = listeningOn != null;
        Phase phase = !open ? Phase.OFF
                : pending != null ? Phase.PASS
                : loadFailed ? Phase.LOAD_FAILED
                : !loaded ? Phase.LOADING
                : timedOut ? Phase.TIMED_OUT
                : listening ? Phase.LISTENING
                : blocked ? Phase.BLOCKED
                : found.isEmpty() ? Phase.NO_NETWORK : Phase.LOADING;
        String address = phase != Phase.LISTENING ? null
                : listeningOn.getHostAddress() + (listeningPort == PREFERRED_PORT ? "" : ":" + listeningPort);
        return new State(phase, address, phase == Phase.LISTENING ? found : Collections.emptyList(), listeningOn,
                code == null ? null : CompanionCrypto.formatCode(code), pairings.snapshot(), pairedName,
                pending == null ? null : pending.sender, preview, unreadable);
    }

    // ---- Called by the protocol on HTTP threads ----

    @Override
    public List<CompanionPairings.Pairing> pairings() {
        return pairings.snapshot();
    }

    @Override
    public synchronized byte[] bootKey() {
        return open && visible && pending == null && boot != null && clock.getAsLong() < codeDeadline ? boot : null;
    }

    @Override
    public String phoneName() {
        return CompanionProtocol.cleanName(phoneName.get());
    }

    @Override
    public CompanionProtocol.PairResult completePairing(byte[] usedBootKey, String browserName, byte[] pairingKey) {
        synchronized (this) {
            byte[] current = bootKey();
            if (current == null || !MessageDigest.isEqual(current, usedBootKey)) {
                return CompanionProtocol.PairResult.REJECTED;
            }
            if (pairings.snapshot().size() >= CompanionPairings.MAX_PAIRINGS) return CompanionProtocol.PairResult.FULL;
            dropCode(); // One attempt, whatever happens next.
        }
        boolean added;
        try {
            added = pairings.add(browserName, pairingKey, System.currentTimeMillis());
        } catch (IOException ex) {
            synchronized (this) {
                loaded = false;
                loadFailed = true;
                update();
            }
            return CompanionProtocol.PairResult.REJECTED;
        }
        synchronized (this) {
            if (added) pairedName = browserName;
            restartWindow();
            update();
        }
        return added ? CompanionProtocol.PairResult.PAIRED : CompanionProtocol.PairResult.FULL;
    }

    @Override
    public synchronized boolean offer(CompanionProtocol.Incoming incoming) {
        if (!open || !visible || timedOut || pending != null) return false;
        pending = incoming;
        preview = null;
        unreadable = false;
        pendingDeadline = clock.getAsLong() + WINDOW_MILLIS;
        update(); // Stops listening first. Reading a large pass takes a moment.
        worker.execute(() -> read(incoming));
        return true;
    }

    // ---- Internals ----

    private void read(CompanionProtocol.Incoming incoming) {
        CompanionPreview result = null;
        try {
            result = CompanionPreview.of(incoming, System.currentTimeMillis());
        } catch (IOException | RuntimeException | OutOfMemoryError | StackOverflowError ex) {
            // Shown as unreadable.
        }
        synchronized (this) {
            if (pending != incoming) return;
            preview = result;
            unreadable = result == null;
            update();
        }
    }

    private void restartWindow() {
        timedOut = false;
        deadline = clock.getAsLong() + WINDOW_MILLIS;
    }

    private void newCode() {
        code = CompanionCrypto.newPairingCode();
        try {
            boot = CompanionCrypto.bootKey(code);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex); // HMAC-SHA-256 exists on every device.
        }
        codeDeadline = clock.getAsLong() + WINDOW_MILLIS;
    }

    private void dropCode() {
        code = null;
        boot = null;
    }

    private void dropPass() {
        pending = null;
        preview = null;
        unreadable = false;
    }

    /** Publishes the state and lets the worker follow. Caller holds the lock. */
    private void update() {
        publish();
        worker.execute(this::reconcile);
    }

    private void publish() {
        State now = state();
        if (listener == null || now.sameAs(published)) return;
        published = now;
        Runnable target = listener;
        main.schedule(() -> {
            synchronized (this) {
                if (listener != target) return;
            }
            target.run();
        }, 0);
    }

    private void reconcile() {
        boolean load;
        synchronized (this) {
            load = open && !loaded && !loadFailed;
        }
        if (load) {
            boolean ok = true;
            try {
                pairings.load();
            } catch (IOException | RuntimeException ex) {
                ok = false;
            }
            synchronized (this) {
                loaded = ok;
                loadFailed = !ok;
                if (ok && open && code == null && pairings.snapshot().isEmpty()) newCode();
            }
        }

        boolean active;
        synchronized (this) {
            active = open && visible;
        }
        List<CompanionNetworks.Candidate> current = active ? networks.get() : Collections.emptyList();

        InetAddress target = null;
        boolean finishResponses;
        synchronized (this) {
            long now = clock.getAsLong();
            if (pending != null && now >= pendingDeadline) {
                dropPass();
                restartWindow();
            }
            if (open && pending == null && now >= deadline) timedOut = true;
            if (code != null && now >= codeDeadline) {
                dropCode();
                if (pairings.snapshot().isEmpty()) timedOut = true;
            }
            if (timedOut) dropCode();
            if (active) found = current;
            finishResponses = pending != null;
            if (open && visible && loaded && !timedOut && pending == null) {
                CompanionNetworks.Candidate best = null;
                for (CompanionNetworks.Candidate c : current) {
                    if (best == null || c.address.equals(chosen)) best = c;
                }
                // Stay where we are unless the user chose something else, the address is gone, or only
                // the VPN was there before.
                if (best != null && !best.address.equals(chosen)) {
                    for (CompanionNetworks.Candidate c : current) {
                        if (c.address.equals(boundTo) && (best.isVpn() || !c.isVpn())) best = c;
                    }
                }
                if (best != null) target = best.address;
            }
        }

        if (server != null && !boundTo.equals(target)) {
            if (finishResponses) {
                server.stopListening(); // The browser still has to learn that the pass arrived.
            } else {
                server.close();
            }
            protocol.reset();
            server = null;
            boundTo = null;
        }
        boolean failed = false;
        if (server == null && target != null) {
            try {
                server = bind(protocol, target);
                server.start();
                boundTo = target;
            } catch (IOException ex) {
                server = null; // The next check tries again.
                failed = true;
            }
        }

        synchronized (this) {
            listeningOn = boundTo;
            listeningPort = server == null ? 0 : server.port();
            blocked = failed;
            publish();
            scheduleCheck();
        }
    }

    /** Tests replace this: not every computer has the addresses they make up. */
    CompanionHttpServer bind(CompanionProtocol protocol, InetAddress address) throws IOException {
        return new CompanionHttpServer(protocol, address, PREFERRED_PORT);
    }

    /** Looks at the network while listening, and at the clock while a pass waits. Otherwise stays idle. */
    private void scheduleCheck() {
        // Every change plans anew. The main thread's timer stands still while the phone sleeps, so an
        // older check may come far too late and must not count as planned.
        long id = ++latestCheck;
        long delay;
        if (open && pending != null) delay = Math.max(0, pendingDeadline - clock.getAsLong());
        else if (open && visible && loaded && !timedOut) delay = CHECK_MILLIS;
        else return;
        main.schedule(() -> check(id), delay);
    }

    private void check(long id) {
        synchronized (this) {
            if (latestCheck != id) return;
        }
        worker.execute(this::reconcile);
    }
}
