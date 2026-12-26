package com.player2.playerengine.tasks.container;

import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.automaton.api.entity.LivingEntityInventory;
import com.player2.playerengine.commands.ScanStorageCommand;
import com.player2.playerengine.commands.WithdrawFromStorageCommand;
import com.player2.playerengine.commands.base.CommandException;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.commands.base.CommandFailureCode;
import com.player2.playerengine.chains.UserTaskChain;
import com.player2.playerengine.containeraccess.*;
import com.player2.playerengine.player2api.AgentConversationData;
import com.player2.playerengine.player2api.AgentSideEffects.CommandExecutionStopReason;
import com.player2.playerengine.player2api.Event;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.tasks.base.Task;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.phys.Vec3;

/** Real command/transfer-core checks. World resolution, navigation, lids and tick scheduling
 * are replaced at their environment boundary; validation, movement and feedback are production.
 * Reflection keeps this fixture from adding a production-only test bypass API. */
final class StorageWithdrawExecutionSelfTest {
    private static final BlockPos POS = new BlockPos(98, 59, -304);

    static void runAll() {
        List<String> failures = new ArrayList<>();
        check("missing-list-executor-feedback", StorageWithdrawExecutionSelfTest::missingList, failures);
        check("scan-withdraw-omitted-counts", StorageWithdrawExecutionSelfTest::scanThenWithdraw, failures);
        check("full-and-part-space", StorageWithdrawExecutionSelfTest::capacity, failures);
        check("changed-live-contents", StorageWithdrawExecutionSelfTest::changedContents, failures);
        if (!failures.isEmpty()) throw new IllegalStateException("M9 execution failures: " + failures);
    }

    private static void check(String name, Checked action, List<String> failures) {
        try {
            action.run();
            System.out.println("M9 execution PASS " + name);
        } catch (Throwable e) {
            Throwable cause = e;
            for (int i = 0; i < 8 && cause.getCause() != null; i++) cause = cause.getCause();
            String detail = cause.toString();
            failures.add(name + ": " + detail.substring(0, Math.min(detail.length(), 240)));
        }
    }

    private static void missingList() throws Exception {
        for (String coords : List.of("98 59 -304", "92 60 -306")) {
            try (Fixture f = new Fixture()) {
                f.chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 5));
                f.controller.inventory.main.set(0, new ItemStack(Items.IRON_INGOT, 7));
                f.execute("@withdraw_from_storage " + coords);
                require(f.controller.task == null, "missing list enqueued a task");
                require(f.chest.getItem(0).getCount() == 5
                        && f.controller.inventory.main.get(0).getCount() == 7
                        && f.controller.inventory.getChangeCount() == 0, "missing list mutated inventory");
                require(f.error != null && f.error.failureCode() == CommandFailureCode.INVALID_ARGUMENT,
                        "missing list must fail INVALID_ARGUMENT");
                String expectedRepair = "Repair: scan this same chest with scan_storage " + coords
                        + " light, then retry withdraw_from_storage with the exact scanned item IDs (omit counts to take"
                        + " all of each listed item). Keep the coordinates from this request; do not guess new ones."
                        + " There is no implicit take-everything mode";
                // The conversation layer bounds the complete error to 384 characters. Assert its
                // actual queued message, including the preserved coordinate-specific suffix.
                String actual = f.feedback.queued().getLast() instanceof Event.InfoMessage info ? info.message() : "";
                String expectedError = "invalid_argument: no items given; expected \"<item>\" or \"<item> <count>\""
                        + " entries separated by \",\" " + expectedRepair;
                require(actual.equals("Command feedback: @withdraw_from_storage " + coords
                        + " FAILED. The error was " + expectedError + "."), "model feedback changed/error was truncated");
                require(f.error.getMessage().endsWith(expectedRepair) && f.error.getMessage().length() <= 384,
                        "exact coordinate-preserving repair absent");
                f.player("message.playerengine.storage.withdraw_fail");
                System.out.println("M9 missing-list model feedback: " + actual);
            }
        }
        for (String args : List.of("98 59", "x 59 -304")) {
            try (Fixture f = new Fixture()) {
                f.execute("@withdraw_from_storage " + args);
                require(f.controller.task == null && f.error != null
                        && !f.error.getMessage().contains("Repair:"), "invalid coordinates acquired a target");
            }
        }
    }

    private static void scanThenWithdraw() throws Exception {
        try (Fixture f = new Fixture()) {
            f.chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 5));
            f.chest.setItem(1, new ItemStack(Items.IRON_INGOT, 17));
            String ids = f.scanIds();
            require(ids.equals("gold_ingot, iron_ingot"), "scan IDs must come from actual contents");
            f.execute("@withdraw_from_storage 98 59 -304 " + ids);
            f.transfer();
            require(f.chest.isEmpty() && f.count(Items.GOLD_INGOT) == 5 && f.count(Items.IRON_INGOT) == 17,
                    "scanned items did not move out of chest");
            require(f.error == null && f.finished, "complete withdrawal did not finish");
            require(f.feedback.infos.stream().anyMatch(s -> s.contains("gold_ingot x5") && s.contains("iron_ingot x17")),
                    "clean receipt did not reach model queue");
            f.player("message.playerengine.storage.withdraw_ok");
        }
    }

    private static void capacity() throws Exception {
        // "There's no room for it" would read as a full chest.
        Component bagFull = Component.translatable("message.playerengine.storage.reason.no_room_in_bag");
        for (int room : List.of(0, 3)) {
            try (Fixture f = new Fixture()) {
                f.chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 5));
                for (int i = 0; i < f.controller.inventory.main.size(); i++)
                    f.controller.inventory.main.set(i, new ItemStack(Items.COBBLESTONE, 64));
                f.controller.inventory.main.set(0, new ItemStack(Items.GOLD_INGOT, 64 - room));
                f.execute("@withdraw_from_storage 98 59 -304 gold_ingot");
                f.transfer();
                require(f.chest.getItem(0).getCount() == 5 - room && f.count(Items.GOLD_INGOT) == 64,
                        "capacity transfer lost items or moved wrong amount");
                require(f.task().entryOutcomes().get(0).moved() == room, "receipt differs from actual movement");
                if (room == 0) {
                    require(f.error != null && f.error.getMessage().contains("cannot hold any gold_ingot")
                            && f.error.getMessage().contains("container has 5"), "full inventory not truthful to model");
                    TranslatableContents player = f.player("message.playerengine.storage.withdraw_fail");
                    require(player.getArgs()[1].equals(Component.translatable("message.playerengine.storage.reason_item",
                            bagFull, Items.GOLD_INGOT.getDescription())), "full inventory not truthful to player");
                } else {
                    require(f.note != null && f.note.contains("gold_ingot x3 of 5 (bot inventory full)"),
                            "partial receipt not truthful to model");
                    TranslatableContents player = f.player("message.playerengine.storage.withdraw_partial");
                    require(player.getArgs()[0].equals(Component.empty().append(Component.translatable(
                            "message.playerengine.item.count", 3, Items.GOLD_INGOT.getDescription())))
                            && player.getArgs()[3].equals(bagFull),
                            "partial player result differs");
                }
            }
        }
    }

    private static void changedContents() throws Exception {
        for (int live : List.of(0, 2)) {
            try (Fixture f = new Fixture()) {
                f.chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 5));
                String ids = f.scanIds();
                f.chest.setItem(0, live == 0 ? ItemStack.EMPTY : new ItemStack(Items.GOLD_INGOT, live));
                f.execute("@withdraw_from_storage 98 59 -304 " + ids);
                f.transfer();
                require(f.chest.isEmpty() && f.count(Items.GOLD_INGOT) == live,
                        "withdraw relied on stale scanned quantity");
                if (live == 0) {
                    require(f.error != null && f.error.getMessage().contains("container has no gold_ingot"),
                            "missing live item not reported");
                    f.player("message.playerengine.storage.withdraw_fail");
                } else {
                    require(f.feedback.infos.stream().anyMatch(s -> s.contains("gold_ingot x2")),
                            "reduced live amount not reported");
                    f.player("message.playerengine.storage.withdraw_ok");
                }
            }
            try (Fixture f = new Fixture()) {
                f.chest.setItem(0, new ItemStack(Items.GOLD_INGOT, 5));
                f.scanIds();
                f.chest.setItem(0, live == 0 ? ItemStack.EMPTY : new ItemStack(Items.GOLD_INGOT, live));
                f.execute("@withdraw_from_storage 98 59 -304 gold_ingot 5");
                f.transfer();
                require(f.count(Items.GOLD_INGOT) == 0 && f.chest.getItem(0).getCount() == live
                        && f.error != null && f.error.getMessage().contains("container has " + live),
                        "explicit count did not revalidate atomically");
                String actual = f.feedback.queued().getLast() instanceof Event.InfoMessage info ? info.message() : "";
                require(actual.endsWith(".") && !actual.endsWith(".."),
                        "insufficient-items feedback must have one final period");
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleContainer chest = new SimpleContainer(27);
        final ResolvedContainer resolved = new ResolvedContainer(chest, ContainerKind.CHEST, POS, null, 27);
        final Controller controller = allocate(Controller.class);
        final Feedback feedback = allocate(Feedback.class);
        final CommandExecutor executor;
        CommandException error;
        boolean finished;
        String note;

        Fixture() throws Exception {
            controller.body = allocate(Body.class);
            controller.id = UUID.randomUUID();
            controller.inventory = new LivingEntityInventory(null);
            controller.playerMessages = new ArrayList<>();
            feedback.id = controller.id;
            feedback.infos = new ArrayList<>();
            set(feedback, "mod", controller);
            set(feedback, "eventQueue", new ConcurrentLinkedDeque<Event>());
            var guard = Class.forName("com.player2.playerengine.player2api.RepeatedCommandFailureGuard").getDeclaredConstructor();
            guard.setAccessible(true);
            set(feedback, "repeatedCommandFailureGuard", guard.newInstance());
            set(controller.body, "uuid", controller.id);
            ConversationManager.queueData.put(controller.id, feedback);
            executor = new CommandExecutor(controller) {
                @Override public String getCommandPrefix() { return "@"; }
                @Override protected UserTaskChain.CompletionContext currentCompletionContext() { return null; }
            };
            executor.registerNewCommand(new WithdrawFromStorageCommand(), new ScanStorageCommand());
        }

        void execute(String line) {
            error = null; finished = false; note = null;
            controller.task = null; controller.callback = null;
            executor.execute(line, () -> {}, () -> finished = true, s -> note = s, e -> {
                error = e;
                feedback.onCommandFinish(new CommandExecutionStopReason.Error(line, e.getMessage(), e.failureCode()));
            });
        }

        String scanIds() throws Exception {
            execute("@scan_storage 98 59 -304 light");
            require(controller.task instanceof ScanContainerTask, "scan command did not create scan task");
            require(POS.equals(get(controller.task, "containerPos")), "scan coordinates changed");
            ServerLevel level = allocate(ServerLevel.class);
            set(level, "dimension", Level.OVERWORLD);
            set(level, "levelData", Proxy.newProxyInstance(WritableLevelData.class.getClassLoader(),
                    new Class<?>[] {WritableLevelData.class}, (p, m, a) -> {
                        if (m.getName().equals("getGameTime")) return 0L;
                        throw new AssertionError("unexpected world access: " + m.getName());
                    }));
            ContainerSnapshot snapshot = ContainerScanService.snapshot(level, resolved, ScanMode.LIGHT, List.of());
            set(controller.task, "snapshot", snapshot);
            set(controller.task, "finished", true);
            controller.callback.run();
            require(finished && error == null && feedback.infos.get(feedback.infos.size() - 1)
                    .contains("98,59,-304"), "scan feedback lost supplied position");
            return snapshot.aggregate().stream().map(c -> StorageItemArgs.displayIdFor(
                    BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(c.registryId()))))
                    .collect(java.util.stream.Collectors.joining(", "));
        }

        BoundedContainerTransferTask task() { return (BoundedContainerTransferTask) controller.task; }

        @SuppressWarnings("unchecked")
        void transfer() throws Exception {
            BoundedContainerTransferTask task = task();
            require(POS.equals(get(task, "targetPos")), "withdraw changed scanned coordinates");
            set(task, "resolved", resolved);
            // Exact production validation/commit/classification functions; environment phases
            // are bypassed, no EntryOutcome or movement algorithm is manufactured by the test.
            List<ScanReportFormatter.EntryFailure> failures = (List<ScanReportFormatter.EntryFailure>) invoke(
                    task, "validateWithdraw", new Class<?>[] {net.minecraft.world.Container.class, LivingEntityInventory.class},
                    chest, controller.inventory);
            if (!failures.isEmpty()) {
                ((List<ScanReportFormatter.EntryFailure>) get(task, "failures")).addAll(failures);
                set(task, "code", failures.get(0).code());
                set(task, "outcome", BoundedContainerTransferTask.Outcome.FAILED);
            } else {
                invoke(task, "transferWithdraw", new Class<?>[] {net.minecraft.world.Container.class, LivingEntityInventory.class},
                        chest, controller.inventory);
                invoke(task, "classifyOutcome", new Class<?>[0]);
            }
            controller.callback.run();
        }

        int count(net.minecraft.world.item.Item item) {
            return controller.inventory.main.stream().filter(s -> s.is(item)).mapToInt(ItemStack::getCount).sum();
        }

        TranslatableContents player(String key) {
            Component last = controller.playerMessages.get(controller.playerMessages.size() - 1);
            require(last.getContents() instanceof TranslatableContents, "player text lost translation key");
            TranslatableContents text = (TranslatableContents) last.getContents();
            require(text.getKey().equals(key), "wrong player outcome: " + text.getKey());
            return text;
        }

        @Override public void close() { ConversationManager.queueData.remove(controller.id, feedback); }
    }

    private static final class Controller extends PlayerEngineController {
        Body body; UUID id; LivingEntityInventory inventory; Task task; Runnable callback;
        List<Component> playerMessages;
        private Controller() { super(null, null, null); }
        @Override public LivingEntity getEntity() { return body; }
        @Override public LivingEntity getPlayer() { return body; }
        @Override public Player getOwner() { return null; }
        @Override public LivingEntityInventory getInventory() { return inventory; }
        @Override public void runUserTask(Task task, Runnable callback) { this.task = task; this.callback = callback; }
        @Override public void reportAgenticProgress(Component message, boolean milestone) { playerMessages.add(message); }
    }

    private static final class Body extends ArmorStand {
        private Body() { super((Level) null, 0, 0, 0); }
        @Override public Vec3 position() { return new Vec3(98, 59, -304); }
        @Override public Component getName() { return Component.empty(); }
    }

    private static final class Feedback extends AgentConversationData {
        UUID id; List<String> infos;
        private Feedback() { super(null); }
        @Override public String getName() { return "M9 fixture"; }
        @Override public UUID getUUID() { return id; }
        @Override public synchronized void onEvent(Event event) {
            if (event instanceof Event.InfoMessage info) infos.add(info.message());
            else throw new AssertionError("unexpected event " + event);
        }
        @SuppressWarnings("unchecked")
        Deque<Event> queued() throws Exception { return (Deque<Event>) get(this, "eventQueue"); }
    }

    private static Field field(Object object, String name) throws Exception {
        for (Class<?> type = object.getClass(); type != null; type = type.getSuperclass()) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); return f; }
            catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
    private static Object get(Object object, String name) throws Exception { return field(object, name).get(object); }
    private static void set(Object object, String name, Object value) throws Exception { field(object, name).set(object, value); }
    private static Object invoke(Object object, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = object.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(object, args);
    }
    private static <T> T allocate(Class<T> type) {
        try {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            Field singleton = unsafe.getDeclaredField("theUnsafe");
            singleton.setAccessible(true);
            return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static void require(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private interface Checked { void run() throws Exception; }
}
