package com.player2.playerengine.player2api;

import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.autonomy.*;
import com.player2.playerengine.automaton.api.IBaritone;
import com.player2.playerengine.automaton.api.entity.*;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.player2api.manager.ConversationManager;
import com.player2.playerengine.state.CompanionDefaultStateServiceRegistry;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.SystemReport;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import sun.misc.Unsafe;

/** Real controller, Baritone, chains, services, conversation and transport; only the Minecraft body,
 * level and server are inert. No pulse transition is injected to make a ways-in check pass. */
final class AutonomyFixture implements AutoCloseable {
    private static final ThreadLocal<Server> AWAIT_SERVER = new ThreadLocal<>();

    /** Round 5: runs one queued server task while a test waits on the server thread (call 1's commit, say). */
    static void drainWhileWaiting() {
        Server server = AWAIT_SERVER.get();
        if (server != null && server.isSameThread()) server.drainOne();
    }
    static final String EMPTY = "{\"message\":\"\",\"command\":\"\"}";
    final Path root;
    final Server server;
    final World world;
    final Person owner;
    Body body;
    PlayerEngineController controller;
    AgentConversationData conversation;
    OfflineChatService transport;
    final List<OfflineChatService> transports = new ArrayList<>();
    final List<PlayerEngineController> controllers = new ArrayList<>();
    final List<Person> people = new ArrayList<>();
    final Character character = new Character("autonomy-fixture", "Ada", "Ada", "", "An independent botanist.", "", new String[0]);
    final List<OfflineChatService.Reply> held = new ArrayList<>();
    final Map<String, String> previousProperties = new HashMap<>();

    AutonomyFixture() throws Exception { this(true); }
    AutonomyFixture(boolean bindImmediately) throws Exception {
        root = Files.createTempDirectory(Files.createDirectories(Path.of("build", "autonomy-fixture")), "case-");
        property("playerengine.selftest.paths", "true");
        property("playerengine.selftest.root", root.resolve("config").toAbsolutePath().toString());
        property("playerengine.selftest.offline", "true");
        Player2ServerConfigHolder.load();
        var config = Player2ServerConfigHolder.copyCurrent();
        config.setRagLiveEnabled(false);
        config.setEnableCommandDecisions(false);
        config.setEnableDeepCheckRephrase(false);
        Player2ServerConfigHolder.setAndSaveChecked(config);
        server = allocate(Server.class);
        server.root = root;
        server.queue = new ConcurrentLinkedQueue<>();
        server.thread = Thread.currentThread();
        AWAIT_SERVER.set(server);
        server.people = allocate(People.class);
        server.people.online = new CopyOnWriteArrayList<>();
        world = allocate(World.class);
        world.border = new net.minecraft.world.level.border.WorldBorder();
        world.server = server;
        world.key = Level.OVERWORLD;
        set(server, "levels", new HashMap<>(Map.of(Level.OVERWORLD, world)));
        world.chunks = allocate(EmptyChunks.class);
        world.type = new net.minecraft.world.level.dimension.DimensionType(OptionalLong.empty(), true, false, false,
                true, 1, true, false, -64, 384, 384, net.minecraft.tags.BlockTags.INFINIBURN_OVERWORLD,
                net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD_EFFECTS, 0,
                new net.minecraft.world.level.dimension.DimensionType.MonsterSettings(false, false,
                        net.minecraft.util.valueproviders.ConstantInt.of(0), 0));
        owner = allocate(Person.class);
        owner.world = world;
        owner.id = UUID.randomUUID();
        owner.name = "Owner";
        owner.lines = new CopyOnWriteArrayList<>();
        position(owner);
        server.people.online.add(owner);
        people.add(owner);
        com.player2.playerengine.player2api.network.TtsClientPreferenceStore.setTtsEnabled(owner.id, false);
        installBody(bindImmediately, UUID.randomUUID());
        AutonomyService.setOwn(server, owner.id, character.id(), true);
    }

    void bind() {
        require(controller.authorizeCompanionDefaultStateBinding(owner.id, owner.name), "production binding");
        requireAttachedTo(pulse(), controller);
        if (!pulse().stopHeld()) controller.getTaskRunner().enable();
    }

    void replaceBody(ResourceKey<Level> dimension, boolean bindImmediately) throws Exception {
        removeBody();
        world.key = dimension;
        installBody(bindImmediately, UUID.randomUUID());
    }

    /** She is unloaded and loaded again: the same companion with a new controller. */
    void reloadBody() throws Exception {
        UUID same = body.id;
        removeBody();
        installBody(true, same);
    }

    private void removeBody() throws Exception {
        var previous = pulse();
        controller.stop(com.player2.playerengine.executor.StopReason.CANCELLED_DISCONNECT);
        requireAttachedTo(previous, null);
        controller.getBlockScanner().close();
        ConversationManager.despwnCompanion(body.id);
        PlayerEngineController.staticControllers.remove(body.id);
        PlayerEngineController.staticAPIServices.remove(body.id);
        controllers.remove(controller);
    }

    private static void requireAttachedTo(AutonomyPulse pulse, Object expected) {
        try {
            var field = AutonomyPulse.class.getDeclaredField("body");
            field.setAccessible(true);
            require(field.get(pulse) == expected, expected == null ? "production stop detached pulse" : "production bind attached pulse");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("pulse attachment observation", failure);
        }
    }

    private void installBody(boolean bindImmediately, UUID id) throws Exception {
        body = allocate(Body.class);
        body.world = world;
        body.id = id;
        body.alive = true;
        body.inventory = new LivingEntityInventory(body);
        body.hunger = new LivingEntityHungerManager();
        position(body);
        // Existing owner data avoids the unrelated legacy global-config migration, which requires a loader.
        Path history = root.resolve("player2npc/persistentdata/owners").resolve(owner.id.toString())
                .resolve(character.id()).resolve("conversation.jsonl");
        Files.createDirectories(history.getParent());
        if (!Files.exists(history)) Files.writeString(history, "");
        body.baritone = new com.player2.playerengine.automaton.Baritone(body);
        controller = new PlayerEngineController(body.baritone, character, "selftest-client", owner);
        controllers.add(controller);
        transport = new OfflineChatService(controller, new Player2PayerResolution.ApiBillingContext(owner, null));
        transport.worldRoot = root;
        transport.followActiveBilling = true;
        transports.add(transport);
        set(controller, "player2apiService", transport);
        PlayerEngineController.staticAPIServices.put(body.id, transport);
        conversation = ConversationManager.getOrCreateEventQueueData(controller);
        if (bindImmediately) bind();
        // Fail on an incomplete environment before a turn's partial-construction fence can consume it.
        com.player2.playerengine.player2api.status.WorldStatus.fromMod(controller);
        com.player2.playerengine.player2api.status.AgentStatus.fromMod(controller);
    }

    record Peer(PlayerEngineController controller, AgentConversationData conversation, OfflineChatService transport, Person owner) {}
    Peer addPeer(String name, boolean anotherOwner) throws Exception {
        Person peerOwner = owner;
        if (anotherOwner) {
            peerOwner = allocate(Person.class);
            peerOwner.world = world;
            peerOwner.id = UUID.randomUUID();
            peerOwner.name = "OtherOwner";
            peerOwner.lines = new CopyOnWriteArrayList<>();
            position(peerOwner);
            server.people.online.add(peerOwner);
            people.add(peerOwner);
            com.player2.playerengine.player2api.network.TtsClientPreferenceStore.setTtsEnabled(peerOwner.id, false);
        }
        Character peerCharacter = new Character("peer-" + name.toLowerCase(Locale.ROOT), name, name, "", "An independent explorer.", "", new String[0]);
        Body peerBody = allocate(Body.class);
        peerBody.world = world;
        peerBody.id = UUID.randomUUID();
        peerBody.alive = true;
        peerBody.inventory = new LivingEntityInventory(peerBody);
        peerBody.hunger = new LivingEntityHungerManager();
        position(peerBody);
        Path history = root.resolve("player2npc/persistentdata/owners").resolve(peerOwner.id.toString())
                .resolve(peerCharacter.id()).resolve("conversation.jsonl");
        Files.createDirectories(history.getParent());
        Files.writeString(history, "");
        peerBody.baritone = new com.player2.playerengine.automaton.Baritone(peerBody);
        var peerController = new PlayerEngineController(peerBody.baritone, peerCharacter, "selftest-client", peerOwner);
        controllers.add(peerController);
        var service = new OfflineChatService(peerController, new Player2PayerResolution.ApiBillingContext(peerOwner, null));
        service.worldRoot = root;
        service.followActiveBilling = true;
        transports.add(service);
        set(peerController, "player2apiService", service);
        PlayerEngineController.staticAPIServices.put(peerBody.id, service);
        require(peerController.authorizeCompanionDefaultStateBinding(peerOwner.id, peerOwner.name), "peer binding");
        AutonomyService.setOwn(server, peerOwner.id, peerCharacter.id(), true);
        peerController.getTaskRunner().enable();
        return new Peer(peerController, ConversationManager.getOrCreateEventQueueData(peerController), service, peerOwner);
    }

    private void property(String key, String value) {
        previousProperties.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    /** 1.20.1 reads the loot table through a mixin, and the self-tests run without mixins. */
    static final class Chest extends net.minecraft.world.level.block.entity.ChestBlockEntity
            implements com.player2.playerengine.mixins.RandomizableContainerAccessor {
        Chest(BlockPos pos, net.minecraft.world.level.block.state.BlockState state) { super(pos, state); }
        @Override public net.minecraft.resources.ResourceLocation getLootTable() { return lootTable; }
    }

    /** An empty chest in a loaded chunk, with the stores a server start prepares for waypoints and block protection. */
    void placeChest(BlockPos pos) throws Exception {
        var state = Blocks.CHEST.defaultBlockState();
        world.chest = new Chest(pos, state);
        world.chunks.loaded = allocate(LoadedChunk.class);
        world.chunks.loaded.world = world;
        // A click on a block does nothing: the inert world can't place one.
        body.hands = new com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager(body) {
            @Override public net.minecraft.world.InteractionResult interactBlock(net.minecraft.world.entity.LivingEntity player, Level level,
                    ItemStack stack, net.minecraft.world.InteractionHand hand, net.minecraft.world.phys.BlockHitResult hit) {
                return net.minecraft.world.InteractionResult.FAIL;
            }
        };
        com.player2.playerengine.agentic.elliegps.EllieGPSRuntimeState.installForServer(server,
                new com.player2.playerengine.agentic.elliegps.EllieGPSMigrationService().prepare(root).createRuntime());
        com.player2.playerengine.structureprotection.PlayerPlacedBlockStore.loadForServer(server);
        controller.getBlockScanner().addBlock(Blocks.CHEST, pos);
    }

    /** The one recipe of this server. */
    void teachSmelting(net.minecraft.world.item.Item raw, net.minecraft.world.item.Item cooked) {
        server.recipes = new net.minecraft.world.item.crafting.RecipeManager();
        server.recipes.replaceRecipes(List.of(new net.minecraft.world.item.crafting.SmeltingRecipe(
                new net.minecraft.resources.ResourceLocation("fixture"), "",
                net.minecraft.world.item.crafting.CookingBookCategory.MISC,
                net.minecraft.world.item.crafting.Ingredient.of(raw), new ItemStack(cooked), 0.1F, 200)));
    }

    AutonomyPulse pulse() { return conversation.autonomyPulse(); }
    /** Round 8: her first free-time decision does not carry the hello (any more); the greeting gets its own turn. */
    void helloInItsOwnTurn() throws Exception { set(conversation, "helloTried", true); }
    /** Arrive at n=3 and a 2,400-tick wait by three real empty replies, never by enter(). */
    void backedOff() throws Exception {
        for (int wait : new int[]{40, 600, 1200}) {
            transport.script(EMPTY, false);
            int before = chats().size();
            ticks(wait);
            await(() -> chats().size() == before + 1, "backoff request");
            settle();
        }
    }
    void expectEntry(String id, int expectedN) throws Exception { expectEntry(id, expectedN, 0); }
    /** quietBefore: quiet ticks of this wait that have passed already. */
    void expectEntry(String id, int expectedN, int quietBefore) throws Exception {
        int before = chats().size();
        var reply = hold();
        int quiet = quietBefore;
        for (int elapsed = 0; quiet < 40 && elapsed < 10_000; elapsed++) {
            boolean wasProcessing = conversation.isProcessingForSelfTest();
            ticks(1);
            // Return/revival greeting gestures are real work. Count quiet ticks, as the contract requires.
            if (!wasProcessing && controller.getTaskRunner().getCurrentTaskChain() == controller.getDefaultStateChain()
                    && controller.getDefaultStateChain().isActive() && !controller.getUserTaskChain().hasActiveForegroundTask()
                    && conversation.queuedEventCountForSelfTest() == 0) quiet++;
            if (quiet < 40) require(chats().size() == before, id + ": no request before quiet tick 40 (at " + quiet + ")");
        }
        require(quiet == 40, id + ": body never became quiet");
        reply.awaitCaptured();
        require(chats().size() == before + 1, id + ": one request at tick 40");
        require(pulse().lastMessage().n() == expectedN, id + ": n=" + expectedN);
        ticks(500);
        require(chats().size() == before + 1, id + ": no duplicate while held");
    }
    void nextOwnReply(String json) throws Exception {
        AutonomyService.setSetupHold(server, owner.id, true);
        ticks(1);
        AutonomyService.setSetupHold(server, owner.id, false);
        transport.script(json, false);
        int before = chats().size();
        advanceToRequest(before);
        settle();
        conversation.clearTtsCooldown(); // the production playback-done acknowledgement
    }
    void advanceToRequest(int before) throws Exception {
        for (int i = 0; i <= AutonomyPulse.CALL_WINDOW_TICKS && chats().size() == before && !conversation.isProcessingForSelfTest(); i++) ticks(1);
        await(() -> chats().size() == before + 1, "next own request");
    }
    void ticks(int count) {
        for (int i = 0; i < count; i++) {
            server.ticks++;
            server.drain();
            for (var current : controllers) current.serverTick();
            PlayerEngineController.staticServerTick(server);
        }
    }
    void settle() throws Exception {
        await(() -> !conversation.isProcessingForSelfTest(), "conversation reply");
        var field = ConversationManager.class.getDeclaredField("llmCompletersByBillingKey");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") var buckets = (Map<String, LLMCompleter>) field.get(null);
        await(() -> buckets.values().stream().allMatch(LLMCompleter::isAvailible), "billing bucket release");
        server.drain();
    }
    OfflineChatService.Reply hold() {
        var reply = transport.script(EMPTY, true);
        held.add(reply);
        return reply;
    }
    List<OfflineChatService.CapturedRequest> chats() {
        return transports.stream().flatMap(t -> t.requests.stream()).filter(r -> OfflineChatService.CHAT.equals(r.endpoint())).toList();
    }
    JsonObject envelope(int index) {
        return com.google.gson.JsonParser.parseString(tail(index)).getAsJsonObject();
    }
    String tail(int index) {
        var messages = chats().get(index).body().getAsJsonArray("messages");
        return messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
    }
    boolean isAutonomy(int index) { return tail(index).contains("\"autonomy\":"); }
    static void await(BooleanSupplier condition, String name) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Server server = AWAIT_SERVER.get();
            if (server != null && server.isSameThread()) server.drainOne();
            Thread.sleep(2);
        }
        require(condition.getAsBoolean(), "timed out: " + name);
    }
    static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    /** Optional targeted reruns; ordinary check has no selector and executes every case. */
    static boolean selectedCase(String id) {
        String selected = System.getProperty("playerengine.autonomy.selftest.cases", "");
        return selected.isBlank() || Arrays.stream(selected.split(",")).map(String::trim)
                .filter(value -> !value.isEmpty()).anyMatch(id::startsWith);
    }
    static boolean hasCaseSelector() { return !System.getProperty("playerengine.autonomy.selftest.cases", "").isBlank(); }
    static <T> T allocate(Class<T> type) throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }
    static void set(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(target, value); return; }
            catch (NoSuchFieldException missing) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }
    static void position(Entity entity) throws Exception {
        set(entity, "type", entity.getType());
        set(entity, "position", new Vec3(0, 64, 0));
        set(entity, "blockPosition", new BlockPos(0, 64, 0));
        set(entity, "bb", new AABB(0, 64, 0, 1, 66, 1));
        set(entity, "deltaMovement", Vec3.ZERO);
        set(entity, "random", net.minecraft.util.RandomSource.create(0));
        set(entity, "stringUUID", entity.getUUID().toString());
        set(entity, "uuid", entity.getUUID());
        set(entity, "dimensions", EntityDimensions.scalable(0.6F, 1.8F));
        set(entity, "activeEffects", new HashMap<>());
        set(entity, "attributes", new net.minecraft.world.entity.ai.attributes.AttributeMap(
                net.minecraft.world.entity.ai.attributes.DefaultAttributes.getSupplier(
                        entity instanceof Person ? EntityType.PLAYER : EntityType.ZOMBIE)));
        set(entity, "fluidHeight", new it.unimi.dsi.fastutil.objects.Object2DoubleArrayMap<>());
        set(entity, "mainSupportingBlockPos", Optional.empty());
        set(entity, "passengers", com.google.common.collect.ImmutableList.of());
        set(entity, "stuckSpeedMultiplier", Vec3.ZERO);
        set(entity, "fluidOnEyes", new HashSet<>());
        var builder = new net.minecraft.network.syncher.SynchedEntityData(entity);
        set(entity, "entityData", builder);
        defineBase(builder, "DATA_SHARED_FLAGS_ID", (byte) 0);
        defineBase(builder, "DATA_AIR_SUPPLY_ID", 300);
        defineBase(builder, "DATA_CUSTOM_NAME_VISIBLE", false);
        defineBase(builder, "DATA_CUSTOM_NAME", Optional.empty());
        defineBase(builder, "DATA_SILENT", false);
        defineBase(builder, "DATA_NO_GRAVITY", false);
        defineBase(builder, "DATA_POSE", Pose.STANDING);
        defineBase(builder, "DATA_TICKS_FROZEN", 0);
        var define = entity.getClass().getDeclaredMethod("initializeData");
        define.setAccessible(true);
        define.invoke(entity);
    }
    @SuppressWarnings("unchecked")
    private static <T> void defineBase(net.minecraft.network.syncher.SynchedEntityData builder, String name, T value) throws Exception {
        Field field = Entity.class.getDeclaredField(name);
        field.setAccessible(true);
        builder.define((net.minecraft.network.syncher.EntityDataAccessor<T>) field.get(null), value);
    }
    @Override public void close() {
        AWAIT_SERVER.remove();
        for (var reply : held) reply.close();
        for (var current : controllers) {
            current.stop(com.player2.playerengine.executor.StopReason.CANCELLED_DISCONNECT);
            current.getBlockScanner().close();
        }
        ConversationManager.shutdownAndResetLLMCompleters();
        ConversationManager.queueData.clear();
        PlayerEngineController.staticControllers.clear();
        PlayerEngineController.staticAPIServices.clear();
        AutonomyService.serverStopped(server);
        CompanionDefaultStateServiceRegistry.shutdown(server);
        if (world.chest != null) {
            com.player2.playerengine.structureprotection.PlayerPlacedBlockStore.get().clear();
            com.player2.playerengine.agentic.elliegps.EllieGPSRuntimeState.stopServer(server);
        }
        com.player2.playerengine.agentic.resume.minecraft.TaskChainRecoveryRuntimeManager.shutdownAll();
        com.player2.playerengine.memory.MemoryStoreRegistry.clearAll(server);
        com.player2.playerengine.player2api.manager.TTSManager.shutdownAndReset();
        for (var person : people) {
            com.player2.playerengine.player2api.network.TtsClientPreferenceStore.clear(person.id);
            JoulesCache.statusSnapshot().remove(person.id.toString());
        }
        for (var entry : previousProperties.entrySet()) {
            if (entry.getValue() == null) System.clearProperty(entry.getKey());
            else System.setProperty(entry.getKey(), entry.getValue());
        }
    }

    static final class Body extends Zombie implements IInventoryProvider, IHungerManagerProvider, IAutomatone,
            com.player2.playerengine.mixins.EntityAccessor,
            com.player2.playerengine.automaton.utils.accessor.ILivingEntityAccessor,
            com.player2.playerengine.automaton.api.entity.IInteractionManagerProvider {
        World world; UUID id; boolean alive; boolean burning; IBaritone baritone;
        /** Round 6 (A1 review tests): the entities this body swung at; a swing is recorded, nothing is hurt. */
        List<Entity> struck;
        @Override public boolean doHurtTarget(Entity target) {
            if (struck == null) struck = new CopyOnWriteArrayList<>();
            struck.add(target);
            return true;
        }
        @Override public void swing(net.minecraft.world.InteractionHand hand) { }
        com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager hands;
        @Override public com.player2.playerengine.automaton.api.entity.LivingEntityInteractionManager getInteractionManager() { return hands; }
        LivingEntityInventory inventory; LivingEntityHungerManager hunger;
        private Body() { super(null); }
        void initializeData() { defineSynchedData(); }
        @Override public EntityType<?> getType() { return EntityType.ZOMBIE; }
        @Override public ServerLevel level() { return world; }
        @Override public MinecraftServer getServer() { return world.server; }
        @Override public UUID getUUID() { return id; }
        @Override public net.minecraft.world.level.ChunkPos chunkPosition() { return new net.minecraft.world.level.ChunkPos(blockPosition()); }
        @Override public boolean isAlive() { return alive; }
        @Override public boolean isOnFire() { return burning; }
        @Override public boolean isInNetherPortal() { return isInsidePortal; }
        @Override public float getHealth() { return alive ? 20F : 0F; }
        @Override public ItemStack getItemBySlot(EquipmentSlot slot) { return ItemStack.EMPTY; }
        @Override public Collection<MobEffectInstance> getActiveEffects() { return List.of(); }
        @Override public int getAirSupply() { return 300; }
        @Override public Component getName() { return Component.literal("Ada"); }
        @Override public LivingEntityInventory getLivingInventory() { return inventory; }
        @Override public LivingEntityHungerManager getHungerManager() { return hunger; }
        @Override public IBaritone getBaritone() { return baritone; }
        @Override public int automatone$getNextAirUnderwater(int air) { return decreaseAirSupply(air); }
        @Override public int automatone$getNextAirOnLand(int air) { return increaseAirSupply(air); }
    }
    static final class Person extends ServerPlayer {
        World world; UUID id; String name; List<Component> lines;
        java.util.function.Consumer<Component> lineObserver;
        private Person() { super(null, null, null); }
        void initializeData() { defineSynchedData(); }
        @Override public EntityType<?> getType() { return EntityType.PLAYER; }
        @Override public boolean isCreative() { return false; }
        @Override public boolean isSpectator() { return false; }
        @Override public com.mojang.authlib.GameProfile getGameProfile() { return new com.mojang.authlib.GameProfile(id, name); }
        @Override public ServerLevel level() { return world; }
        @Override public MinecraftServer getServer() { return world.server; }
        @Override public UUID getUUID() { return id; }
        @Override public net.minecraft.world.level.ChunkPos chunkPosition() { return new net.minecraft.world.level.ChunkPos(blockPosition()); }
        @Override public Component getName() { return Component.literal(name); }
        private void receive(Component line) { lines.add(line); if (lineObserver != null) lineObserver.accept(line); }
        @Override public void displayClientMessage(Component line, boolean action) { receive(line); }
        @Override public void sendSystemMessage(Component line) { receive(line); }
    }
    static final class People extends PlayerList {
        List<ServerPlayer> online;
        private People() { super(null, null, null, 1); }
        @Override public List<ServerPlayer> getPlayers() { return List.copyOf(online); }
        @Override public ServerPlayer getPlayer(UUID id) { return online.stream().filter(p -> p.getUUID().equals(id)).findFirst().orElse(null); }
        @Override public ServerPlayer getPlayerByName(String name) { return online.stream().filter(p -> p.getName().getString().equals(name)).findFirst().orElse(null); }
    }
    static final class World extends ServerLevel {
        Server server; ResourceKey<Level> key; EmptyChunks chunks; BlockPos fireCell; BlockPos solidCell;
        net.minecraft.world.level.block.entity.ChestBlockEntity chest;
        net.minecraft.world.level.block.entity.BlockEntity furnace;
        List<Entity> drops; // null: nothing lies on the ground
        net.minecraft.world.level.dimension.DimensionType type;
        net.minecraft.world.level.border.WorldBorder border;
        private World() { super(null, null, null, null, null, null, null, false, 0, null, false, null); }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return key; }
        @Override public net.minecraft.world.level.dimension.DimensionType dimensionType() { return type; }
        @Override public net.minecraft.world.level.border.WorldBorder getWorldBorder() {
            return border;
        }
        @Override public net.minecraft.server.level.ServerChunkCache getChunkSource() { return chunks; }
        /** Round 7: the biome in worldStatus. There is no biome source here. */
        @Override public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> getBiome(BlockPos pos) {
            return net.minecraft.core.Holder.direct(null);
        }
        @Override public boolean isRaining() { return false; }
        @Override public boolean isThundering() { return false; }
        @Override public BlockPos getSharedSpawnPos() { return new BlockPos(0, 64, 0); }
        @Override public BlockState getBlockState(BlockPos pos) { return pos.equals(fireCell) ? Blocks.FIRE.defaultBlockState()
                : pos.equals(solidCell) ? Blocks.STONE.defaultBlockState()
                : chest != null && pos.equals(chest.getBlockPos()) ? chest.getBlockState() : Blocks.AIR.defaultBlockState(); }
        @Override public net.minecraft.world.level.StructureManager structureManager() {
            return new net.minecraft.world.level.StructureManager(this, null, null) {
                @Override public boolean hasAnyStructureAt(BlockPos pos) { return false; }
            };
        }
        @Override public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) { return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState(); }
        @Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            if (furnace != null && pos.equals(furnace.getBlockPos())) return furnace;
            return chest != null && pos.equals(chest.getBlockPos()) ? chest : null;
        }
        @Override public net.minecraft.world.item.crafting.RecipeManager getRecipeManager() { return server.getRecipeManager(); }
        @Override public boolean addFreshEntity(Entity entity) { return drops != null && drops.add(entity); }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public Difficulty getDifficulty() { return Difficulty.PEACEFUL; }
        @Override public long getGameTime() { return server.ticks; }
        @Override public long getDayTime() { return 1000; }
        @Override public List<ServerPlayer> players() { return server.people.getPlayers(); }
        /** Round 7: a player who is online but not in this dimension, as the entity tracker sees it. */
        Entity elsewhere;
        @Override public Iterable<Entity> getAllEntities() {
            List<Entity> all = new ArrayList<>(server.people.getPlayers());
            if (drops != null) all.addAll(drops);
            all.remove(elsewhere);
            return all;
        }
        @Override public Entity getEntity(UUID id) {
            var controller = PlayerEngineController.staticControllers.get(id);
            return controller != null && controller.getWorld() == this ? controller.getEntity() : server.people.getPlayer(id);
        }
        @Override public <T extends Entity> void getEntities(EntityTypeTest<Entity, T> type, AABB box, Predicate<? super T> predicate, List<? super T> out, int cap) { }
    }
    private static final class EmptyChunks extends net.minecraft.server.level.ServerChunkCache implements com.player2.playerengine.automaton.utils.accessor.ServerChunkManagerAccessor {
        LoadedChunk loaded;
        private EmptyChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public net.minecraft.world.level.chunk.LevelChunk automatone$getChunkNow(int x, int z) { return loaded; }
        @Override public net.minecraft.world.level.chunk.LevelChunk getChunkNow(int x, int z) { return loaded; }
        @Override public boolean hasChunk(int x, int z) { return false; }
    }
    /** Stands for every chunk; its blocks are those of the world. */
    private static final class LoadedChunk extends net.minecraft.world.level.chunk.LevelChunk {
        World world;
        private LoadedChunk() { super(null, (net.minecraft.world.level.ChunkPos) null); }
        @Override public BlockState getBlockState(BlockPos pos) { return world.getBlockState(pos); }
        @Override public boolean isEmpty() { return false; }
        @Override public net.minecraft.world.level.chunk.LevelChunkSection[] getSections() { return SECTIONS; }
        @Override public int getMinBuildHeight() { return -64; }
    }
    /** Block searches by section see only air. */
    private static final net.minecraft.world.level.chunk.LevelChunkSection[] SECTIONS = airSections();
    private static net.minecraft.world.level.chunk.LevelChunkSection[] airSections() {
        var sections = new net.minecraft.world.level.chunk.LevelChunkSection[24];
        try { for (int i = 0; i < sections.length; i++) sections[i] = allocate(AirSection.class); }
        catch (Exception impossible) { throw new AssertionError(impossible); }
        return sections;
    }
    private static final class AirSection extends net.minecraft.world.level.chunk.LevelChunkSection {
        private AirSection() { super(null, null); }
        @Override public boolean hasOnlyAir() { return true; }
        @Override public BlockState getBlockState(int x, int y, int z) { return Blocks.AIR.defaultBlockState(); }
    }
    private static final net.minecraft.core.RegistryAccess.Frozen REGISTRIES = net.minecraft.core.RegistryAccess
            .fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
    private static final net.minecraft.world.item.crafting.RecipeManager NO_RECIPES =
            new net.minecraft.world.item.crafting.RecipeManager();
    static final class Server extends MinecraftServer {
        int ticks; Path root; People people; Queue<Runnable> queue; Thread thread;
        net.minecraft.world.item.crafting.RecipeManager recipes;
        boolean pauseDrain;
        boolean stopped;
        private Server() { super(null, null, null, null, null, null, null, null); }
        // Recheck await's predicate between reply commit and command start: tests exercise that real gap.
        void drainOne() {
            if (pauseDrain) return;
            Runnable next = queue.poll();
            if (next != null) next.run();
        }
        void drain() { Runnable next; while (!pauseDrain && (next = queue.poll()) != null) next.run(); }
        @Override public void execute(Runnable job) { queue.add(job); }
        // A task for a later tick (the command decision's continuation) runs from the same queue.
        @Override public void tell(net.minecraft.server.TickTask task) { queue.add(task); }
        @Override public boolean isRunning() { return !stopped; }
        @Override public boolean isStopped() { return stopped; }
        @Override public boolean isSameThread() { return Thread.currentThread() == thread; }
        @Override public PlayerList getPlayerList() { return people; }
        @Override public Path getWorldPath(LevelResource resource) { return root.resolve(resource.getId()); }
        @Override public int getTickCount() { return ticks; }
        @Override public boolean isDedicatedServer() { return false; }
        @Override public net.minecraft.core.RegistryAccess.Frozen registryAccess() { return REGISTRIES; }
        @Override public net.minecraft.world.item.crafting.RecipeManager getRecipeManager() { return recipes == null ? NO_RECIPES : recipes; }
        @Override public net.minecraft.server.packs.resources.ResourceManager getResourceManager() { return null; }
        @Override protected boolean initServer() { throw new AssertionError("No live server"); }
        @Override public int getOperatorUserPermissionLevel() { return 4; }
        @Override public int getFunctionCompilationLevel() { return 2; }
        @Override public boolean shouldRconBroadcast() { return false; }
        @Override public SystemReport fillServerSystemReport(SystemReport report) { return report; }
        @Override public int getRateLimitPacketsPerSecond() { return 0; }
        @Override public boolean isEpollEnabled() { return false; }
        @Override public boolean isCommandBlockEnabled() { return false; }
        @Override public boolean isPublished() { return false; }
        @Override public boolean shouldInformAdmins() { return false; }
        /** Round 5: a test of the command decision makes the owner the host of this world (the payer rules ask). */
        boolean singleplayerOwner;
        @Override public boolean isSingleplayerOwner(com.mojang.authlib.GameProfile profile) { return singleplayerOwner; }
    }
}
