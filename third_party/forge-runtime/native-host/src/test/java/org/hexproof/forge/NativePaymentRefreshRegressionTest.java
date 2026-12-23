// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Hexproof contributors
package org.hexproof.forge;

import com.google.gson.*;
import forge.game.GameStage;
import forge.game.StaticEffect;
import forge.game.StaticEffects;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.input.InputPayMana;
import forge.gamemodes.match.input.InputSyncronizedBase;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.PlayerControllerHuman;
import forge.util.ThreadUtil;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.hexproof.forge.NativeCallbackRegressionTest.card;
import static org.hexproof.forge.NativeCallbackRegressionTest.require;

/** A payment's refreshes stay exclusive with its running mana callback, its completion and the cast it releases.
 *  The dispatcher is the game's single UI thread (NativeExecution's EDT). */
public final class NativePaymentRefreshRegressionTest {
    private static final String DISPATCHER = "Hexproof-Native-EDT";
    private static final List<String> SCENARIOS = List.of("overlap", "completion-manual", "completion-auto",
            "completion-life", "nested", "stale", "cancel-nested", "concede-nested", "close-nested",
            "callback-failure", "callback-failure-life");

    public static void main(String[] args) throws Exception {
        NativeProfile.create();
        ExecutorService rpc = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "payment-refresh-rpc");
            thread.setDaemon(true);
            return thread;
        });
        try (NativeGuiBase base = new NativeGuiBase(args[0])) {
            GuiBase.setInterface(base.proxy());
            FModel.initialize(null, prefs -> {
                prefs.setPref(FPref.DECKGEN_CARDBASED, false);
                prefs.setPref(FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, true);
                prefs.setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS, false);
                return null;
            });
            for (String scenario : args.length > 1 ? List.of(args[1]) : SCENARIOS) {
                run(base, scenario, rpc);
                System.out.println("PASS native payment refresh " + scenario);
            }
        } finally {
            rpc.shutdownNow();
        }
    }

    private static void run(NativeGuiBase base, String scenario, ExecutorService rpc) throws Exception {
        // Only the nested-fee scenarios need a source with a mana cost and a source to pay it.
        boolean nested = scenario.contains("nested");
        try (Stage stage = Stage.open(base, scenario, rpc, scenario.endsWith("life") ? "Vault Skirge" : "Grizzly Bears",
                nested ? new String[]{"Forest", "Forest", "Sol Ring", "Prismite"} : new String[]{"Forest", "Forest"})) {
            try {
                switch (scenario) {
                    case "overlap" -> overlap(stage);
                    case "completion-manual" -> completion(stage, false, false);
                    case "completion-auto" -> completion(stage, true, false);
                    case "completion-life" -> completion(stage, false, true);
                    case "nested" -> nested(stage);
                    case "stale" -> stale(stage);
                    case "cancel-nested" -> cancelNested(stage);
                    case "concede-nested" -> concedeNested(stage);
                    case "close-nested" -> closeNested(stage);
                    case "callback-failure" -> callbackFailure(stage, false);
                    case "callback-failure-life" -> callbackFailure(stage, true);
                    default -> throw new IllegalArgumentException("Unknown payment refresh scenario: " + scenario);
                }
            } catch (AssertionError | IllegalStateException failure) {
                // Keep the engine's own terminal capsule beside the broken assertion.
                for (int wait = 0; wait < 500 && !stage.session.hasFailed() && !stage.closed; wait++) Thread.sleep(10);
                if (stage.session.hasFailed()) System.out.println("NATIVE_FAILURE " + stage.session.failureInfo());
                throw failure;
            }
        }
    }

    /** The original overlap: InputProxy's refresh of a real payment during a real source activation. */
    private static void overlap(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.cast(input -> {
            if (steps.getAndIncrement() != 0) return stage.tap(stage.find("Forest", 1));
            stage.activate(stage.tap(stage.find("Forest", 0)));
            boolean locked = stage.payment.isPaymentActionPending();
            int refreshes = stage.refreshOnDispatcher();
            boolean owned = stage.owner.getController() == stage.controller;
            boolean pending = stage.payment.isPaymentActionPending();
            stage.releaseCallback();
            require(refreshes == 0 && locked && owned && pending, "Payment refresh ran during its mana callback: staticPasses="
                    + refreshes + " locked=" + locked + " owned=" + owned + " pending=" + pending);
            return null;
        });
        stage.assertCast(20, 2, 2);
    }

    /** The last mana is applied: an old refresh arrives while the payment completes. */
    private static void completion(Stage stage, boolean auto, boolean life) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        int lastStep = auto ? 0 : 1;
        stage.cast(input -> {
            int step = steps.getAndIncrement();
            if (step < lastStep) return life ? action("life:2") : stage.tap(stage.find("Forest", 0));
            stage.activate(auto ? pay() : stage.tap(stage.find("Forest", life ? 0 : 1)));
            // Let the callback apply the final mana, then hold it inside the payment's completion.
            stage.armCompletion();
            stage.releaseCallback();
            stage.awaitCompletion();
            boolean pending = stage.payment.isPaymentActionPending();
            boolean overlapped = !stage.queueOldRefresh();
            int refreshes = stage.passes.dispatcherPasses.get() - stage.dispatcherRefreshes;
            // The cast released by this payment resumes into its own static pass.
            stage.parkGameThread();
            stage.releaseCompletion();
            if (overlapped) {
                // Only a runtime that hands the payment over before completion gets here.
                System.out.println("REFRESH_OVERLAP completion auto=" + auto + " life=" + life);
                stage.passes.releaseDispatcher();
                stage.awaitFailure();
                throw new AssertionError("Old refresh scanned static effects while the payment completed");
            }
            require(pending && refreshes == 0, "Old refresh reached the payment while it completed: pending="
                    + pending + " staticPasses=" + refreshes);
            stage.awaitGameThread();
            stage.assertStaleRefreshIgnored();
            stage.releaseGameThread();
            return null;
        });
        stage.assertCast(life ? 18 : 20, life ? 1 : 2, life ? 1 : 2);
    }

    /** A real nested source fee: removing the fee input queues the parent's refresh by itself. */
    private static void nested(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        AtomicReference<InputPayMana> parentPayment = new AtomicReference<>();
        stage.cast(input -> {
            String type = input.get("type").getAsString();
            InputPayMana parent = parentPayment.get();
            if (type.equals("chooseFromSelection")) return selection(4);
            require(type.equals("payManaCost"), "Unexpected nested input: " + input);
            int step = steps.getAndIncrement();
            if (step == 0) {
                parentPayment.set(stage.payment);
                return stage.tap(stage.find("Prismite"));
            }
            if (step != 1) {
                require(input.get("manaCost").getAsString().equals("{1}"), "Nested source did not pay its color: " + input);
                return stage.tap(stage.find("Forest", 0));
            }
            require(input.get("manaCost").getAsString().equals("{2}"), "Nested fee prompt changed: " + input);
            InputPayMana feeInput = stage.payment;
            CountingLatch feeLatch = stage.latch;
            stage.holdDispatcher();
            stage.dispatcherRefreshes = stage.passes.dispatcherPasses.get();
            boolean overlapped = !stage.finishNestedFee(stage.tap(stage.find("Sol Ring")));
            if (overlapped) {
                stage.releaseCallback();
                stage.awaitCallbackSettled();
                System.out.println("REFRESH_OVERLAP nested fee");
                stage.passes.releaseDispatcher();
                stage.awaitFailure();
                throw new AssertionError("Parent refresh scanned static effects while its mana callback ran");
            }
            boolean restored = parent.isAwaitingInput() && !feeInput.isAwaitingInput() && feeLatch.releases.get() == 1;
            boolean pending = parent.isPaymentActionPending();
            boolean owned = stage.owner.getController() == stage.controller;
            SpellAbility cast = stage.spell.getSpellAbilities().get(0);
            boolean paying = stage.owner.getPaidForSA() == cast && cast.getManaCostBeingPaid() != null;
            int feeReleases = feeLatch.releases.get();
            int refreshes = stage.passes.dispatcherPasses.get() - stage.dispatcherRefreshes;
            String prompt = stage.session.prompt(0);
            stage.releaseCallback();
            require(restored && pending && owned && paying && refreshes == 0 && prompt.isEmpty(),
                    "Parent payment changed while its callback ran: feeRemoved=" + restored + " pending=" + pending
                            + " owned=" + owned + " paying=" + paying + " feeReleases=" + feeReleases
                            + " staticPasses=" + refreshes + " prompt=" + prompt);
            return null;
        });
        stage.assertCast(20, 2, 1);
        SpellAbility fee = stage.find("Prismite").getManaAbilities().get(0);
        require(stage.find("Sol Ring").isTapped() && fee.getPayingMana().size() == 2
                        && stage.find("Forest", 0).isTapped() && !stage.find("Forest", 1).isTapped(),
                "Nested source fee or final source lost its payment");
    }

    /** Queued work for a cancelled or replaced payment changes neither that payment nor its successor. */
    private static void stale(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.cast(input -> {
            if (steps.getAndIncrement() == 0) return stage.tap(stage.find("Forest", 0));
            boolean actionable = input.get("manaCost").getAsString().equals("{1}") && input.get("canAutoPay").getAsBoolean()
                    && input.getAsJsonArray("actions").asList().stream()
                    .anyMatch(value -> value.getAsJsonObject().get("type").getAsString().equals("undoMana"));
            require(actionable, "Part payment did not refresh its own prompt: " + input);
            return cancel();
        });
        stage.assertNotCast(0);
        stage.assertStaleRefreshIgnored();

        InputPayMana cancelled = stage.payment;
        steps.set(0);
        stage.cast(input -> {
            if (steps.getAndIncrement() != 0) return cancel();
            require(stage.payment != cancelled, "Replacement payment reused a cancelled input");
            stage.activate(stage.tap(stage.find("Forest", 1)));
            int refreshes = stage.refreshOnDispatcher(cancelled);
            boolean untouched = refreshes == 0 && stage.payment.isAwaitingInput() && stage.payment.isPaymentActionPending()
                    && stage.latch.releases.get() == 0 && stage.owner.getController() == stage.controller
                    && stage.session.prompt(0).isEmpty();
            stage.releaseCallback();
            require(untouched, "Cancelled payment's queued refresh changed its replacement: staticPasses=" + refreshes);
            return null;
        });
        stage.assertNotCast(0);
    }

    private static void cancelNested(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.cast(input -> {
            int step = steps.getAndIncrement();
            if (step == 1) {
                require(input.get("manaCost").getAsString().equals("{2}"), "Nested fee prompt changed: " + input);
                return cancel();
            }
            if (step == 2) {
                boolean restored = input.get("manaCost").getAsString().equals("{1}{G}") && !stage.find("Sol Ring").isTapped()
                        && stage.owner.getManaPool().isEmpty();
                require(restored, "Cancelled fee did not restore the parent payment: " + input);
            }
            return step == 0 ? stage.tap(stage.find("Prismite")) : cancel();
        });
        stage.assertNotCast(0);
        require(stage.find("Prismite").getManaAbilities().get(0).getPayingMana().isEmpty(), "Cancelled fee kept paid mana");
    }

    private static void concedeNested(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.cast(input -> {
            if (steps.getAndIncrement() != 0) {
                stage.submitRaw(concession());
                return null;
            }
            return stage.tap(stage.find("Prismite"));
        });
        stage.awaitCastReturned();
        require(stage.session.game.isGameOver() && !stage.session.hasFailed(), "Concession during a nested fee did not end the game: over="
                + stage.session.game.isGameOver() + " failed=" + stage.session.hasFailed());
    }

    private static void closeNested(Stage stage) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.cast(input -> {
            if (steps.getAndIncrement() == 0) return stage.tap(stage.find("Prismite"));
            stage.session.close();
            stage.closed = true;
            return null;
        });
        stage.awaitCastReturned();
        require(stage.closed, "Session close during a nested fee did not return");
    }

    /** A failing callback keeps the terminal diagnostic and completes nothing. */
    private static void callbackFailure(Stage stage, boolean life) throws Exception {
        AtomicInteger steps = new AtomicInteger();
        stage.expectFailure = true;
        stage.cast(input -> {
            if (life && steps.getAndIncrement() == 0) return action("life:2");
            stage.activate(stage.tap(stage.find("Forest", 0)));
            stage.failCallback();
            stage.releaseCallback();
            return null;
        });
        JsonObject capsule = stage.session.failureInfo();
        require(capsule != null && capsule.get("kind").getAsString().equals("engine_exception")
                        && capsule.get("boundary").getAsString().equals("game_callback"),
                "Failing mana callback lost its terminal diagnostic: " + capsule);
        CountDownLatch settled = new CountDownLatch(1);
        stage.laterOnDispatcher(settled::countDown);
        require(settled.await(10, TimeUnit.SECONDS), "Dispatcher did not settle after the callback failure");
        SpellAbility cast = stage.spell.getSpellAbilities().get(0);
        boolean idle = stage.latch.releases.get() == 0 && stage.owner.getPaidForSA() == cast
                && cast.getManaCostBeingPaid() != null && stage.owner.getLife() == 20 && !stage.castResult
                && stage.session.game.getStack().isEmpty()
                && stage.passes.dispatcherPasses.get() == stage.dispatcherRefreshes;
        require(idle, "Failing mana callback completed or refreshed its payment: releases=" + stage.latch.releases
                + " paidFor=" + stage.owner.getPaidForSA() + " cost=" + cast.getManaCostBeingPaid() + " cast=" + stage.castResult
                + " stack=" + stage.session.game.getStack().size() + " life=" + stage.owner.getLife()
                + " dispatcherPasses=" + (stage.passes.dispatcherPasses.get() - stage.dispatcherRefreshes));
        try {
            stage.session.prompt(0);
            throw new AssertionError("Failed session still published a payment prompt");
        } catch (IllegalStateException expected) {
            require(stage.session.hasFailed(), "Failed session reported a different error: " + expected.getMessage());
        }
    }

    private static JsonObject action(String id) {
        JsonObject output = NativeSession.object("type", "act");
        output.addProperty("actionId", id);
        return output;
    }
    private static JsonObject pay() { return NativeSession.object("type", "pay"); }
    private static JsonObject cancel() { return NativeSession.object("type", "cancel"); }
    private static JsonObject selection(int index) {
        JsonObject output = NativeSession.object("type", "selectionDecision");
        JsonArray chosen = new JsonArray();
        chosen.add(index);
        output.add("chosenIndices", chosen);
        return output;
    }
    private static JsonObject concession() {
        JsonObject response = NativeSession.object("type", "directive");
        response.addProperty("player", 0);
        response.add("directive", NativeSession.object("type", "concede"));
        return response;
    }
    private static JsonObject paymentResponse(JsonObject output) {
        JsonObject response = NativeSession.object("type", "payManaCost");
        response.add("output", output);
        return response;
    }

    private interface Responder { JsonObject respond(JsonObject input) throws Exception; }

    private static final class Stage implements AutoCloseable {
        final NativeGuiBase base;
        final NativeSession session;
        final Player owner;
        final Object controller;
        final StaticPasses passes;
        final Card spell;
        final Card courser;
        final ExecutorService rpc;
        final List<Card> sources = new ArrayList<>();
        final List<Future<String>> submitted = new ArrayList<>();
        final AtomicReference<Thread> gameThread = new AtomicReference<>();
        volatile InputPayMana payment;
        volatile CountingLatch latch;
        volatile StaticPasses.Gate callbackGate, gameGate;
        private final AtomicBoolean completionArmed = new AtomicBoolean();
        private volatile Thread completionThread;
        private volatile CountDownLatch completionEntered = new CountDownLatch(1), completionReleased = new CountDownLatch(1);
        private boolean completionHooked;
        volatile CountDownLatch dispatcherGate;
        volatile int dispatcherRefreshes;
        volatile boolean closed, expectFailure, castResult, castReturned;
        private final ThreadUtil.Scope scope;

        private Stage(NativeGuiBase base, NativeSession session, ThreadUtil.Scope scope, StaticPasses passes,
                     Card spell, Card courser, ExecutorService rpc) {
            this.base = base; this.session = session; this.scope = scope; this.passes = passes;
            this.spell = spell; this.courser = courser; this.rpc = rpc;
            owner = session.game.getPlayers().get(0);
            controller = owner.getController();
        }

        static Stage open(NativeGuiBase base, String scenario, ExecutorService rpc, String spellName, String... sources) throws Exception {
            NativeSession session = new NativeSession(NativeIsolationRegressionTest.setup("payment-refresh-" + scenario, 42), base);
            ThreadUtil.Scope scope = session.context.enter();
            boolean opened = false;
            try {
                base.setTestSession(session);
                session.game.setAge(GameStage.Play);
                Player owner = session.game.getPlayers().get(0);
                session.game.setStartingPlayer(owner);
                session.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, owner, false, 2);
                Stage stage = new Stage(base, session, scope, observe(session.game),
                        card(session.game, owner, spellName, ZoneType.Hand),
                        card(session.game, owner, "Centaur Courser", ZoneType.Battlefield), rpc);
                for (String source : sources)
                    stage.put(source);
                stage.put("Glorious Anthem");
                stage.put("Glorious Anthem");
                stage.courser.setController(owner, session.game.getNextTimestamp());
                // A split card makes every highlight scan recalculate static effects.
                card(session.game, owner, "Fire // Ice", ZoneType.Hand);
                session.game.getAction().checkStaticAbilities();
                require(stage.courser.getNetPower() == 5 && stage.courser.getNetToughness() == 5,
                        "Fixture lost its continuous effects");
                opened = true;
                return stage;
            } finally {
                if (!opened) {
                    scope.close();
                    session.close();
                }
            }
        }

        private Card put(String name) {
            Card card = card(session.game, owner, name, ZoneType.Battlefield);
            card.setController(owner, session.game.getNextTimestamp());
            sources.add(card);
            return card;
        }
        Card find(String name) { return find(name, 0); }
        Card find(String name, int index) {
            return sources.stream().filter(card -> card.getName().equals(name)).skip(index).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No fixture card " + name + "#" + index));
        }
        JsonObject tap(Card source) { return action("card:" + source.getId()); }

        @Override public void close() {
            passes.releaseAll();
            passes.releaseDispatcher();
            completionReleased.countDown();
            CountDownLatch gate = dispatcherGate;
            if (gate != null) gate.countDown();
            for (Future<String> future : submitted) future.cancel(true);
            try {
                scope.close();
            } finally {
                session.close();
            }
        }

        /** Casts the fixture spell, letting the responder orchestrate each published decision. */
        void cast(Responder responder) throws Exception {
            SpellAbility ability = spell.getSpellAbilities().get(0);
            session.context.gameExecutor().execute(() -> {
                gameThread.set(Thread.currentThread());
                try {
                    castResult = owner.getController().playChosenSpellAbility(ability);
                    session.publish(owner, NativeSession.object("type", "testComplete"), ignored -> () -> { }, false);
                } catch (Throwable error) { session.fail(error); }
                finally { castReturned = true; }
            });
            long seen = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                if (closed) return;
                if (expectFailure && session.hasFailed()) return;
                require(!session.hasFailed(), "Native session failed: " + session.failureInfo());
                if (session.gameOver()) return;
                String raw = session.prompt(0);
                if (raw.isEmpty()) { Thread.sleep(2); continue; }
                JsonObject envelope = JsonParser.parseString(raw).getAsJsonObject();
                long promptId = envelope.get("promptId").getAsLong();
                if (promptId == seen) { Thread.sleep(2); continue; }
                JsonObject input = envelope.getAsJsonObject("input");
                if (input.get("type").getAsString().equals("testComplete")) return;
                seen = promptId;
                if (input.get("type").getAsString().equals("payManaCost")) track();
                JsonObject output = responder.respond(input);
                if (output == null) continue;
                JsonObject response = NativeSession.object("type", input.get("type").getAsString());
                response.add("output", output);
                session.submit(response);
            }
            throw new AssertionError("Payment refresh regression did not reach its decision");
        }

        private void track() throws Exception {
            InputPayMana current = (InputPayMana) session.guis.get(0).human.getInputProxy().getInput();
            if (current != payment) {
                payment = current;
                Field latchField = InputSyncronizedBase.class.getDeclaredField("cdlDone");
                latchField.setAccessible(true);
                CountDownLatch present = (CountDownLatch) latchField.get(current);
                if (!(present instanceof CountingLatch)) {
                    present = new CountingLatch(present);
                    latchField.set(current, present);
                }
                latch = (CountingLatch) present;
            }
        }

        /** Accepts the current payment response off-thread and parks that callback in a static pass. */
        void activate(JsonObject output) throws Exception {
            callbackGate = passes.park(null);
            dispatcherRefreshes = passes.dispatcherPasses.get();
            submitAsync(output);
            require(callbackGate.entered.await(20, TimeUnit.SECONDS), "Mana callback did not reach a static pass: enginePasses="
                    + passes.enginePasses + " failed=" + session.hasFailed() + " " + (session.hasFailed() ? session.failureInfo().get("causes") : ""));
        }
        void submitAsync(JsonObject output) { submitted.add(rpc.submit(() -> session.submit(paymentResponse(output)))); }
        void submitRaw(JsonObject response) { submitted.add(rpc.submit(() -> session.submit(response))); }
        void parkGameThread() { gameGate = passes.park(gameThread.get()); }

        /** Parks the callback inside the payment's stop(), after done() and before its latch is released. */
        void armCompletion() throws Exception {
            completionThread = passes.callback.get();
            completionEntered = new CountDownLatch(1);
            completionReleased = new CountDownLatch(1);
            if (!completionHooked) {
                // InputPayMana.onStop clears the highlight set through the controller's GUI.
                PlayerControllerHuman human = session.guis.get(0).human;
                IGuiGame gui = human.getGui();
                human.setGui((IGuiGame) Proxy.newProxyInstance(IGuiGame.class.getClassLoader(), new Class<?>[]{IGuiGame.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("clearWeaklySelectable") && Thread.currentThread() == completionThread
                                    && completionArmed.compareAndSet(true, false)) {
                                completionEntered.countDown();
                                hold(completionReleased);
                            }
                            try {
                                return method.invoke(gui, arguments);
                            } catch (InvocationTargetException error) {
                                throw error.getCause();
                            }
                        }));
                completionHooked = true;
            }
            completionArmed.set(true);
        }
        void awaitCompletion() throws InterruptedException {
            require(completionEntered.await(20, TimeUnit.SECONDS), "Mana callback did not reach the payment's completion");
        }
        void releaseCompletion() { completionReleased.countDown(); }
        void releaseCallback() { passes.release(callbackGate); }
        /** The engine fails inside the parked mana transaction once that pass continues. */
        void failCallback() { passes.failAtRelease(callbackGate); }
        void releaseGameThread() { passes.release(gameGate); }
        void laterOnDispatcher(Runnable task) { base.later(task); }
        /** A ended game or closed session must unwind the thread that waited for the payment. */
        void awaitCastReturned() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!castReturned) {
                require(System.nanoTime() < deadline, "Cast did not return after its payment ended");
                Thread.sleep(2);
            }
        }

        /** Waits until engine threads stop recalculating static effects. */
        void awaitCallbackSettled() throws InterruptedException {
            long quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < quiet) {
                require(System.nanoTime() < deadline, "Mana callback did not settle");
                int passes = this.passes.enginePasses.get();
                Thread.sleep(5);
                if (this.passes.enginePasses.get() != passes) quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
            }
        }
        void awaitFailure() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!session.hasFailed() && System.nanoTime() < deadline) Thread.sleep(5);
        }
        void awaitGameThread() throws InterruptedException {
            require(gameGate.entered.await(20, TimeUnit.SECONDS), "Resumed cast did not reach its static pass");
        }

        void holdDispatcher() throws InterruptedException {
            CountDownLatch entered = new CountDownLatch(1);
            dispatcherGate = new CountDownLatch(1);
            CountDownLatch gate = dispatcherGate;
            base.later(() -> {
                entered.countDown();
                hold(gate);
            });
            require(entered.await(20, TimeUnit.SECONDS), "Dispatcher gate did not start");
        }
        void releaseDispatcherGate() { dispatcherGate.countDown(); }

        /** Runs every refresh entry of {@code target} on the dispatcher; returns the static passes it started. */
        int refreshOnDispatcher() throws Exception { return refreshOnDispatcher(payment); }
        int refreshOnDispatcher(InputPayMana target) throws Exception {
            AtomicInteger refreshes = new AtomicInteger(-1);
            base.andWait(() -> {
                int before = passes.dispatcherPasses.get();
                target.showMessageInitial();
                try {
                    Method update = InputPayMana.class.getDeclaredMethod("updateMessage");
                    update.setAccessible(true);
                    update.invoke(target);
                    Method changed = InputPayMana.class.getDeclaredMethod("onStateChanged");
                    changed.setAccessible(true);
                    changed.invoke(target);
                } catch (ReflectiveOperationException error) {
                    throw new AssertionError("Payment refresh is not reachable", error);
                }
                refreshes.set(passes.dispatcherPasses.get() - before);
            });
            return refreshes.get();
        }

        /** Queues the refresh InputProxy queues for a restored parent, behind a held dispatcher.
         *  @return true when the dispatcher finished it without entering a static pass. */
        boolean finishNestedFee(JsonObject output) throws InterruptedException {
            // The fee's source runs its own callback; learn that thread before the parent resumes.
            StaticPasses.Gate feeSource = passes.park(null);
            submitAsync(output);
            releaseDispatcherGate();
            require(feeSource.entered.await(20, TimeUnit.SECONDS), "Fee source callback did not reach a static pass");
            callbackGate = passes.park(null, passes.callback.get());
            passes.parkDispatcher();
            passes.release(feeSource);
            require(callbackGate.entered.await(20, TimeUnit.SECONDS), "Parent callback did not resume past its removed fee input");
            CountDownLatch settled = new CountDownLatch(1);
            base.later(settled::countDown);
            return dispatcherSettles(settled);
        }
        /** Queues an old refresh while the payment's callback is parked.
         *  @return true when the dispatcher finished it without entering a static pass. */
        boolean queueOldRefresh() throws InterruptedException {
            passes.parkDispatcher();
            base.later(() -> payment.showMessageInitial());
            CountDownLatch settled = new CountDownLatch(1);
            base.later(settled::countDown);
            return dispatcherSettles(settled);
        }
        /** @return true when the dispatcher reached {@code done} before entering a static pass. */
        private boolean dispatcherSettles(CountDownLatch done) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            try {
                while (!done.await(1, TimeUnit.MILLISECONDS)) {
                    require(System.nanoTime() < deadline, "Dispatcher did not settle");
                    if (passes.dispatcherEntered.getCount() == 0) return false;
                }
                return true;
            } finally {
                passes.disarmDispatcher();
            }
        }

        /** The current payment has ended: none of its queued refresh entries may do anything. */
        void assertStaleRefreshIgnored() throws Exception {
            int enginePasses = passes.enginePasses.get();
            int releases = latch.releases.get();
            int stack = session.game.getStack().size();
            int life = owner.getLife();
            String prompt = session.prompt(0);
            int refreshes = refreshOnDispatcher();
            boolean ignored = refreshes == 0 && latch.releases.get() == releases && owner.getController() == controller
                    && owner.getPaidForSA() == null && session.prompt(0).equals(prompt) && passes.enginePasses.get() == enginePasses
                    && session.game.getStack().size() == stack && owner.getLife() == life
                    && courser.getNetPower() == 5 && courser.getNetToughness() == 5;
            require(ignored, "Finished payment's queued refresh changed game or payment state: staticPasses=" + refreshes
                    + " releases=" + latch.releases + " paidFor=" + owner.getPaidForSA() + " stack=" + session.game.getStack().size()
                    + " life=" + owner.getLife() + " power=" + courser.getNetPower() + "/" + courser.getNetToughness());
        }
        /** @param tappedForests how many of the two fixture Forests the payment tapped */
        void assertCast(int life, int paidMana, int tappedForests) {
            SpellAbility cast = spell.getSpellAbilities().get(0);
            long tapped = sources.stream().filter(card -> card.getName().equals("Forest") && card.isTapped()).count();
            boolean castOnce = castResult && spell.isInZone(ZoneType.Stack) && session.game.getStack().size() == 1
                    && latch.releases.get() == 1 && owner.getPaidForSA() == null && cast.getManaCostBeingPaid() == null
                    && !payment.isAwaitingInput() && owner.getLife() == life && owner.getManaPool().isEmpty()
                    && owner.getController() == controller && cast.getPayingMana().size() == paidMana && tapped == tappedForests;
            boolean effects = courser.getNetPower() == 5 && courser.getNetToughness() == 5;
            require(castOnce && effects, "Payment did not complete exactly one unchanged cast: cast=" + castResult
                    + " zone=" + spell.getZone() + " stack=" + session.game.getStack().size() + " releases=" + latch.releases
                    + " paidFor=" + owner.getPaidForSA() + " cost=" + cast.getManaCostBeingPaid()
                    + " awaiting=" + payment.isAwaitingInput() + " life=" + owner.getLife()
                    + " pool=" + owner.getManaPool().totalMana() + " power=" + courser.getNetPower() + "/" + courser.getNetToughness()
                    + " paid=" + cast.getPayingMana().size() + " tappedForests=" + tapped);
        }
        void assertNotCast(int floatingMana) {
            boolean unchanged = !castResult && spell.isInZone(ZoneType.Hand) && latch.releases.get() == 1
                    && owner.getPaidForSA() == null && spell.getSpellAbilities().get(0).getManaCostBeingPaid() == null
                    && owner.getManaPool().totalMana() == floatingMana && owner.getController() == controller
                    && courser.getNetPower() == 5 && session.game.getStack().isEmpty();
            require(unchanged, "Cancelled payment changed the game: cast=" + castResult + " zone=" + spell.getZone()
                    + " releases=" + latch.releases + " pool=" + owner.getManaPool().totalMana());
        }
    }

    private static void hold(CountDownLatch latch) {
        try {
            require(latch.await(30, TimeUnit.SECONDS), "Test gate was not released");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test gate interrupted", error);
        }
    }

    @SuppressWarnings("unchecked")
    private static StaticPasses observe(forge.game.Game game) throws Exception {
        Field effects = StaticEffects.class.getDeclaredField("staticEffects");
        effects.setAccessible(true);
        StaticPasses passes = new StaticPasses((Map<StaticAbility, StaticEffect>) effects.get(game.getStaticEffects()));
        effects.set(game.getStaticEffects(), passes);
        return passes;
    }

    /** Counts payment release and still wakes the game thread waiting on the real latch. */
    private static final class CountingLatch extends CountDownLatch {
        private final CountDownLatch waiting;
        final AtomicInteger releases = new AtomicInteger();
        CountingLatch(CountDownLatch waiting) {
            super(1);
            this.waiting = waiting;
        }
        @Override public void countDown() {
            releases.incrementAndGet();
            waiting.countDown();
            super.countDown();
        }
    }

    /** Test-only view of the real static-effect map: one thread may be parked at a static pass,
     *  and every pass records whether the dispatcher or an engine thread started it. */
    private static final class StaticPasses extends HashMap<StaticAbility, StaticEffect> {
        private static final long serialVersionUID = 1L;
        /** One parked static pass; a null target parks any engine thread except {@code except}. */
        static final class Gate {
            final Thread target, except;
            final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
            private final AtomicBoolean claimed = new AtomicBoolean();
            volatile boolean failOnRelease;
            Gate(Thread target, Thread except) { this.target = target; this.except = except; }
            boolean matches(Thread thread) {
                return (target == null || target == thread) && except != thread && !claimed.get();
            }
        }
        final AtomicReference<Thread> callback = new AtomicReference<>();
        volatile CountDownLatch dispatcherEntered = new CountDownLatch(1), dispatcherReleased = new CountDownLatch(1);
        private final AtomicBoolean parkDispatcher = new AtomicBoolean();
        private final List<Gate> gates = new CopyOnWriteArrayList<>();
        final AtomicInteger enginePasses = new AtomicInteger(), dispatcherPasses = new AtomicInteger();

        StaticPasses(Map<StaticAbility, StaticEffect> effects) { super(effects); }
        Gate park(Thread target) { return park(target, null); }
        Gate park(Thread target, Thread except) {
            Gate gate = new Gate(target, except);
            gates.add(gate);
            return gate;
        }
        /** The engine fails inside this parked pass once it is released. */
        static void failAtRelease(Gate gate) { gate.failOnRelease = true; }
        static void release(Gate gate) { gate.released.countDown(); }
        void releaseAll() { gates.forEach(gate -> gate.released.countDown()); }
        void parkDispatcher() {
            dispatcherEntered = new CountDownLatch(1);
            dispatcherReleased = new CountDownLatch(1);
            parkDispatcher.set(true);
        }
        void disarmDispatcher() { parkDispatcher.set(false); }
        void releaseDispatcher() { dispatcherReleased.countDown(); }

        private Gate claim(Thread thread) {
            for (Gate gate : gates)
                if (gate.matches(thread) && gate.claimed.compareAndSet(false, true)) return gate;
            return null;
        }

        private Collection<StaticEffect> direct() { return super.values(); }

        @Override public Collection<StaticEffect> values() {
            return new AbstractCollection<>() {
                @Override public Iterator<StaticEffect> iterator() { return observed(direct().iterator()); }
                @Override public int size() { return direct().size(); }
            };
        }

        private Iterator<StaticEffect> observed(Iterator<StaticEffect> pass) {
            return new Iterator<>() {
                private boolean started;
                private void start() {
                    if (started) return;
                    started = true;
                    Thread thread = Thread.currentThread();
                    boolean dispatcher = thread.getName().equals(DISPATCHER);
                    (dispatcher ? dispatcherPasses : enginePasses).incrementAndGet();
                    Gate gate = dispatcher ? null : claim(thread);
                    if (gate != null) {
                        callback.set(thread);
                        gate.entered.countDown();
                        hold(gate.released);
                        // A parked engine thread may fail inside the pass it was parked in.
                        if (gate.failOnRelease) throw new IllegalStateException("Injected mana callback failure");
                    } else if (dispatcher && parkDispatcher.compareAndSet(true, false)) {
                        dispatcherEntered.countDown();
                        hold(dispatcherReleased);
                    }
                }
                @Override public boolean hasNext() { start(); return pass.hasNext(); }
                @Override public StaticEffect next() { start(); return pass.next(); }
            };
        }
    }
}
