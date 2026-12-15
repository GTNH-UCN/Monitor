package dev.ruikoto.gtnhmonitor.gt;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;

import dev.ruikoto.gtnhmonitor.model.FaultObservation.Change;
import dev.ruikoto.gtnhmonitor.model.FaultObservation.Kind;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot;
import dev.ruikoto.gtnhmonitor.model.RecipeSnapshot.Resource;

/** 只有游戏线程接触此队列。身份恢复期间即刻冻结配方和故障边沿，不阻止区块释放。 */
final class StartupEvents<T> {

    static final int MAX_EVENTS = 4096;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private final BiConsumer<Long, Boolean> gaps;
    private final Deque<Event<T>> events = new ArrayDeque<>();
    private final Map<T, State<T>> states = new WeakHashMap<>();
    private int bytes;

    StartupEvents(BiConsumer<Long, Boolean> gaps) {
        this.gaps = gaps;
    }

    int size() { return events.size(); }

    boolean pending(T tile) {
        return !events.isEmpty() && states.containsKey(tile);
    }

    // 中断发生在本机队尾之后。即便队列已满，也不会丢失边界或为没有历史的机器分配状态。
    void interruptRecipe(T tile) {
        State<T> state = states.get(tile);
        if (state != null) state.tail.interruptedAfter = true;
    }

    private State<T> stateFor(T tile, int meta) {
        State<T> state = states.get(tile);
        // 原地替换 MTE 可以不经过 invalidate。旧型号事件不能参与新型号去重或在换回时复活。
        if (state != null && state.tail.meta != meta) {
            invalidate(tile);
            return null;
        }
        return state;
    }

    void recipe(T tile, int meta, long tick, long now, RecipeSnapshot recipe, int parallel) {
        State<T> state = stateFor(tile, meta);
        if (recipe == null || events.size() >= MAX_EVENTS) {
            interruptRecipe(tile);
            gaps.accept(now, true);
            return;
        }
        long cost = 128 + textSize(recipe.recipeId);
        for (Resource resource : recipe.inputs) cost += resourceSize(resource);
        for (Resource resource : recipe.outputs) cost += resourceSize(resource);
        if (cost > MAX_BYTES - bytes) {
            interruptRecipe(tile);
            gaps.accept(now, true);
            return;
        }
        if (state == null) state = states.computeIfAbsent(tile, State::new);
        state.tail = new Event<>(state, meta, tick, now, recipe, parallel, null, null, null, false, (int) cost);
        events.addLast(state.tail);
        bytes += (int) cost;
    }

    private static long resourceSize(Resource r) {
        return 128L + textSize(r.kind) + textSize(r.registryId) + textSize(r.nbt)
            + textSize(r.name) + textSize(r.amount) + textSize(r.unit);
    }

    private static long textSize(String value) {
        return value == null ? 0L : 48L + 2L * value.length();
    }

    void fault(T tile, int meta, long tick, long now, Change change, Kind kind, String reason, boolean preserve) {
        State<T> state = stateFor(tile, meta);
        // 正常扣能和推进每 tick 都会触发，连续同一信号仅保留首个边沿。
        if (state != null && state.change == change && state.kind == kind && state.preserve == preserve) return;
        long cost = textSize(reason);
        if (events.size() >= MAX_EVENTS || cost > MAX_BYTES - bytes) {
            if (change == Change.STARTED) interruptRecipe(tile);
            gaps.accept(now, false);
            return;
        }
        if (state == null) state = states.computeIfAbsent(tile, State::new);
        state.change = change;
        state.kind = kind;
        state.preserve = preserve;
        state.tail = new Event<>(state, meta, tick, now, null, 0, change, kind, reason, preserve, (int) cost);
        events.addLast(state.tail);
        bytes += (int) cost;
    }

    void invalidate(T tile) {
        State<T> state = states.remove(tile);
        if (state != null) state.clear();
    }

    Event<T> poll() {
        Event<T> event = events.pollFirst();
        if (event != null) {
            bytes -= event.bytes;
            if (event.state.tail == event) states.remove(event.state.get(), event.state);
        }
        return event;
    }

    void dropped(Event<T> event) {
        gaps.accept(event.now, event.recipe != null);
    }

    void close() {
        while (!events.isEmpty()) dropped(poll());
    }

    private static final class State<T> extends WeakReference<T> {
        Event<T> tail;
        Change change;
        Kind kind;
        boolean preserve;

        State(T tile) { super(tile); }
    }

    static final class Event<T> {
        private final State<T> state;

        final int meta;
        final long tick;
        final long now;
        final RecipeSnapshot recipe;
        final int parallel;
        final Change change;
        final Kind kind;
        final String reason;
        final boolean preserve;
        final int bytes;
        boolean interruptedAfter;

        T tile() { return state.get(); }

        Event(State<T> state, int meta, long tick, long now, RecipeSnapshot recipe, int parallel,
            Change change, Kind kind, String reason, boolean preserve, int bytes) {
            this.state = state;
            this.meta = meta;
            this.tick = tick;
            this.now = now;
            this.recipe = recipe;
            this.parallel = parallel;
            this.change = change;
            this.kind = kind;
            this.reason = reason;
            this.preserve = preserve;
            this.bytes = bytes;
        }
    }
}
