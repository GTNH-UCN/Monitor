package dev.ruikoto.gtnhplatform.simulator.ae;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** 独立假 AE 网络。模拟器不链接游戏 API，正式 Mod 无法调用它。 */
public final class SimulatedAe {

    public enum State {
        REJECTED, ACCEPTED, COMPLETED, STORED, UNKNOWN
    }

    public enum Interruption {
        NONE, CONSUMED_BEFORE_SUBMIT, SUBMITTED_WITHOUT_RECEIPT
    }

    public record Item(String registryId, int metadata, String nbtHash) {
        public Item {
            if (registryId == null || !registryId.matches("[A-Za-z0-9_.-]{1,80}:[A-Za-z0-9_./-]{1,96}")
                || (nbtHash != null && !nbtHash.matches("[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("精确物品标识不合法");
            }
        }
    }

    public record Network(UUID registeredId, UUID bootId, long generation, String gameBuildId) {
        public Network {
            Objects.requireNonNull(registeredId);
            Objects.requireNonNull(bootId);
            if (generation < 1 || gameBuildId == null || !gameBuildId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) {
                throw new IllegalArgumentException("网络代次或构建不合法");
            }
        }
    }

    public record Player(UUID playerId, long authVersion, boolean enabled, boolean online, boolean read, boolean craft,
        Set<UUID> networkGrants) {
        public Player {
            Objects.requireNonNull(playerId);
            if (authVersion < 0) {
                throw new IllegalArgumentException("权限代次不合法");
            }
            networkGrants = Set.copyOf(networkGrants);
        }
    }

    public record Pattern(long revision, long availableInput, long onHand) {
        public Pattern {
            if (revision < 1 || availableInput < 0 || onHand < 0) {
                throw new IllegalArgumentException("样板版本或物品数量不合法");
            }
        }
    }

    public record Order(UUID accountId, UUID playerId, UUID orderId, long authVersion, long previewVersion,
        Network network, Item item, long quantity, long patternRevision, long expiresAt) {
        public Order {
            Objects.requireNonNull(accountId);
            Objects.requireNonNull(playerId);
            Objects.requireNonNull(orderId);
            Objects.requireNonNull(network);
            Objects.requireNonNull(item);
            if (authVersion < 0 || previewVersion < 1 || quantity < 1 || patternRevision < 1 || expiresAt < 1) {
                throw new IllegalArgumentException("预演代次、数量或时限不合法");
            }
        }
    }

    public record Permit(UUID intentId, Order order) {
        public Permit {
            Objects.requireNonNull(intentId);
            Objects.requireNonNull(order);
        }

        private String journalClaim() {
            // 所有字符串已验证字符边界，分隔符不会出现在字段中。
            Network net = order.network;
            Item item = order.item;
            return String.join("|", intentId.toString(), order.accountId.toString(), order.playerId.toString(), order.orderId.toString(),
                Long.toString(order.authVersion), Long.toString(order.previewVersion), net.registeredId.toString(),
                net.bootId.toString(), Long.toString(net.generation), net.gameBuildId, item.registryId,
                Integer.toString(item.metadata), item.nbtHash == null ? "" : item.nbtHash, Long.toString(order.quantity),
                Long.toString(order.patternRevision), Long.toString(order.expiresAt));
        }
    }

    public record Result(State state, String reason, String craftingId) {}

    private static final int PREVIEW_CAPACITY = 128;
    private final Clock clock;
    private final LeaseJournal journal;
    private final Map<UUID, Player> players = new HashMap<>();
    private final Map<UUID, Grid> grids = new HashMap<>();
    private final Map<UUID, Order> previews = new HashMap<>();
    private final Supplier<String> fakeSubmit;
    private boolean writesEnabled;
    private int submissions;

    public SimulatedAe(Path journalDirectory, Clock clock) throws IOException {
        this(journalDirectory, clock, () -> "sim-" + UUID.randomUUID());
    }

    SimulatedAe(Path journalDirectory, Clock clock, Supplier<String> fakeSubmit) throws IOException {
        this.clock = Objects.requireNonNull(clock);
        this.journal = new LeaseJournal(journalDirectory);
        this.fakeSubmit = Objects.requireNonNull(fakeSubmit);
    }

    public synchronized void register(Network network, Map<Item, Pattern> items, boolean writesAllowed) {
        Grid previous = grids.get(network.registeredId);
        if (previous != null && !previous.identity.equals(network) && network.generation <= previous.identity.generation) {
            throw new IllegalArgumentException("网络实例变化需要递增代次");
        }
        grids.put(network.registeredId, new Grid(network, Map.copyOf(items), writesAllowed));
    }

    public synchronized void refreshPlayer(UUID accountId, Player player) {
        Player previous = players.get(accountId);
        if (previous != null && player.authVersion < previous.authVersion) {
            throw new IllegalArgumentException("权限代次不能回退");
        }
        players.put(accountId, player);
    }

    public synchronized void enableWrites(boolean enabled) {
        writesEnabled = enabled;
    }

    /** 独立的在线玩家及读范围核验。合成权限不会开放库存。 */
    public synchronized Optional<Map<Item, Pattern>> inventory(UUID account, Network expected) {
        Player player = players.get(account);
        Grid grid = grids.get(expected.registeredId);
        if (!eligible(player, expected) || !player.read || grid == null || !grid.identity.equals(expected)) {
            return Optional.empty();
        }
        return Optional.of(grid.slots);
    }

    /** 保存假网络预演，不调用假合成。 */
    public synchronized Result preview(Order order) {
        String failure = validate(order);
        if (failure != null) {
            return denied(failure);
        }
        Order previous = previews.get(order.orderId);
        if (previous != null && !previous.equals(order) && (!previous.accountId.equals(order.accountId)
            || order.previewVersion <= previous.previewVersion)) {
            return denied("preview_conflict");
        }
        previews.values().removeIf(preview -> clock.millis() >= preview.expiresAt);
        if (previous == null && previews.size() >= PREVIEW_CAPACITY) {
            return denied("queue_full");
        }
        previews.put(order.orderId, order);
        return new Result(State.ACCEPTED, "preview_only", null);
    }

    /** 本地模拟器的同步入口。消费文件持久化后才允许调用假合成。 */
    public synchronized Result execute(Permit permit, Interruption interruption) throws IOException {
        Order order = permit.order;
        String claim = permit.journalClaim();
        LeaseJournal.Reconciliation previous = journal.query(order.orderId, claim);
        if (previous.status() != LeaseJournal.Status.ABSENT) {
            return known(previous);
        }
        String failure = validate(order);
        if (failure != null) {
            return denied(failure);
        }
        Grid grid = grids.get(order.network.registeredId);
        if (!writesEnabled || !grid.writesAllowed) {
            return denied("write_disabled");
        }
        if (!order.equals(previews.get(order.orderId))) {
            return denied("preview_changed");
        }
        if (!journal.consume(order.orderId, claim)) {
            return known(journal.query(order.orderId, claim));
        }
        previews.remove(order.orderId);
        if (interruption == Interruption.CONSUMED_BEFORE_SUBMIT) {
            return unknown();
        }
        // 模拟线程在执行边沿再检查有效期和当前预演。真实执行需独立权限链路。
        if (clock.millis() >= order.expiresAt) {
            return unknown();
        }
        submissions++;
        String craftingId = fakeSubmit.get();
        if (interruption == Interruption.SUBMITTED_WITHOUT_RECEIPT) {
            return unknown();
        }
        journal.accept(order.orderId, craftingId);
        return new Result(State.ACCEPTED, "submitted", craftingId);
    }

    /** 假合成完成和物品入库是不同观测。 */
    public synchronized Result observe(Permit permit, boolean completed, boolean stored) throws IOException {
        Result prior = known(journal.query(permit.order.orderId, permit.journalClaim()));
        if (prior.craftingId == null) {
            return prior;
        }
        State state = prior.state;
        if (completed && state == State.ACCEPTED) {
            journal.observe(permit.order.orderId, prior.craftingId, false);
            state = State.COMPLETED;
        }
        if (stored && state == State.COMPLETED) {
            journal.observe(permit.order.orderId, prior.craftingId, true);
            state = State.STORED;
        }
        return new Result(state, "observed", prior.craftingId);
    }

    public synchronized int submissions() {
        return submissions;
    }

    private String validate(Order order) {
        Player player = players.get(order.accountId);
        if (!eligible(player, order.network) || !player.craft || !player.playerId.equals(order.playerId)
            || player.authVersion != order.authVersion) {
            return "permission_changed";
        }
        if (clock.millis() >= order.expiresAt) {
            return "expired";
        }
        Grid grid = grids.get(order.network.registeredId);
        if (grid == null || !grid.identity.equals(order.network)) {
            return "network_changed";
        }
        Pattern pattern = grid.slots.get(order.item);
        if (pattern == null || pattern.revision != order.patternRevision) {
            return "pattern_changed";
        }
        if (pattern.availableInput < order.quantity) {
            return "insufficient_input";
        }
        return null;
    }

    private static boolean eligible(Player player, Network network) {
        return player != null && player.enabled && player.online && player.networkGrants.contains(network.registeredId);
    }

    private static Result known(LeaseJournal.Reconciliation reconciliation) {
        return switch (reconciliation.status()) {
            case ABSENT -> denied("missing_lease");
            case CONFLICT -> denied("lease_conflict");
            case CONSUMED -> unknown();
            case RECEIPT -> new Result(State.ACCEPTED, "recorded", reconciliation.craftingId());
            case COMPLETED -> new Result(State.COMPLETED, "recorded", reconciliation.craftingId());
            case STORED -> new Result(State.STORED, "recorded", reconciliation.craftingId());
        };
    }

    private static Result denied(String reason) {
        return new Result(State.REJECTED, reason, null);
    }

    private static Result unknown() {
        return new Result(State.UNKNOWN, "reconciliation_required", null);
    }

    private record Grid(Network identity, Map<Item, Pattern> slots, boolean writesAllowed) {}
}
