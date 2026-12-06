package net.gahvila.aula.general.effects;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.kyori.adventure.key.Key;
import net.minestom.server.MinecraftServer;
import net.minestom.server.codec.Result;
import net.minestom.server.codec.Transcoder;
import net.minestom.server.instance.Clock;
import net.minestom.server.instance.Instance;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import net.minestom.server.world.clock.WorldClock;
import net.minestom.server.world.timeline.Timeline;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.function.Supplier;

/**
 * Dynamically drives the custom Minecraft 26.3 'gahvila:aurora' WorldClock & Timeline
 * natively through Minestom's per-instance Clock API, alongside smooth time/aurora controls.
 */
public class LobbyAtmosphereManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(LobbyAtmosphereManager.class);

    public enum AuroraMode {
        AUTO,
        OFF,
        SOFT,
        NORMAL,
        STORM,
        CUSTOM,
        CYCLE
    }

    public enum TimeMode {
        REALTIME,
        FIXED,
        CYCLE
    }

    public static final Key AURORA_CLOCK_KEY = Key.key("gahvila", "aurora");
    public static final Key AURORA_TIMELINE_KEY = Key.key("gahvila", "aurora");

    private static final ZoneId HELSINKI_ZONE = ZoneId.of("Europe/Helsinki");
    private static final long MONTH_CACHE_MS = 60_000L;

    private static final long DUSK_START = 12_400L;
    private static final long DUSK_END = 13_600L;
    private static final long DAWN_START = 22_400L;
    private static final long DAWN_END = 23_600L;

    public static final int TICK_CALM = 0;
    public static final int TICK_SOFT = 300;
    public static final int TICK_NORMAL = 600;
    public static final int TICK_STORM = 850;

    private final Supplier<Instance> lobbyInstanceSupplier;
    private final RegistryKey<WorldClock> auroraClockKey;
    private @Nullable Task task;
    private @Nullable Task realtimeSyncTask;
    private volatile boolean running = false;

    // Aurora state
    private AuroraMode auroraMode = AuroraMode.AUTO;
    private int customAuroraTick = TICK_NORMAL;
    private double currentClockTick = 0.0;
    private int lastSentTick = -1;
    private boolean clockPaused = false;
    private double breathePhase = 0.0;
    private double auroraCycleSeconds = 20.0;
    private double auroraCycleProgress = 0.0;

    // Smooth aurora transition state
    private boolean auroraTransitioning = false;
    private double auroraTransStart = 0.0;
    private double auroraTransTarget = 0.0;
    private int auroraTransElapsed = 0;
    private int auroraTransDuration = 0;

    // Time override & smooth transition state
    private TimeMode timeMode = TimeMode.REALTIME;
    private double currentWorldTime = 0.0;
    private double fixedWorldTime = 6000.0;
    private double timeCycleSecondsPerDay = 30.0;
    private boolean timeTransitioning = false;
    private boolean timeTransitionReturningToRealtime = false;
    private double timeTransStart = 0.0;
    private double timeTransDelta = 0.0;
    private int timeTransElapsed = 0;
    private int timeTransDuration = 0;

    private int tickCounter = 0;
    private @Nullable Month cachedHelsinkiMonth;
    private long cachedMonthAtMs = 0L;

    /**
     * Must be called BEFORE creating the lobby InstanceContainer so the instance
     * automatically initializes a ClockInstance for {@code gahvila:aurora}.
     */
    public static RegistryKey<WorldClock> registerAuroraClockAndTimeline(@Nullable Path timelineJsonPath) {
        var clockRegistry = MinecraftServer.getWorldClockRegistry();
        RegistryKey<WorldClock> clockKey = clockRegistry.register(AURORA_CLOCK_KEY, WorldClock.create());
        LOGGER.info("[Atmosphere] Registered custom WorldClock '{}'", AURORA_CLOCK_KEY.asString());

        if (timelineJsonPath != null && Files.isRegularFile(timelineJsonPath)) {
            try {
                String json = Files.readString(timelineJsonPath, StandardCharsets.UTF_8);
                JsonElement element = JsonParser.parseString(json);
                Result<Timeline> decoded = Timeline.REGISTRY_CODEC.decode(Transcoder.JSON, element);
                if (decoded instanceof Result.Ok<Timeline>(Timeline timeline)) {
                    MinecraftServer.getTimelineRegistry().register(AURORA_TIMELINE_KEY, timeline);
                    LOGGER.info("[Atmosphere] Loaded custom aurora Timeline from {}", timelineJsonPath);
                } else if (decoded instanceof Result.Error<Timeline>(String message)) {
                    LOGGER.warn("[Atmosphere] Failed to decode aurora timeline {}: {}", timelineJsonPath, message);
                }
            } catch (Exception ex) {
                LOGGER.warn("[Atmosphere] Error reading aurora timeline {}: {}", timelineJsonPath, ex.getMessage());
            }
        }
        return clockKey;
    }

    public LobbyAtmosphereManager(Supplier<Instance> lobbyInstanceSupplier, RegistryKey<WorldClock> auroraClockKey) {
        this.lobbyInstanceSupplier = lobbyInstanceSupplier;
        this.auroraClockKey = auroraClockKey;
    }

    private Instance activeInstance() {
        return lobbyInstanceSupplier.get();
    }

    /**
     * Immediately pushes the current world time and aurora clock tick onto a newly swapped seasonal instance.
     */
    public void onInstanceSwapped() {
        this.clockPaused = false;
        this.lastSentTick = -1;
        long targetTime = isTimeOverridden()
                ? ((long) Math.round(currentWorldTime) % 24_000L)
                : computeHelsinkiMinecraftTime();
        activeInstance().setTime(targetTime);
        pauseAuroraClock();
        syncAuroraNow();
    }

    public void start() {
        if (task != null) {
            return;
        }
        this.running = true;

        // Initial sync + pause aurora clock (start directly at resolved target so boot never ramps 1 Hz SetTimePackets)
        pauseAuroraClock();
        activeInstance().setTime(computeHelsinkiMinecraftTime());
        this.currentClockTick = resolveTargetAuroraTick();
        syncAuroraNow();

        // Main 1-tick loop
        this.task = MinecraftServer.getSchedulerManager()
                .buildTask(this::tick)
                .delay(TaskSchedule.tick(20))
                .repeat(TaskSchedule.tick(1))
                .schedule();

        // 10-second Helsinki realtime sync loop (matching Aula.timeSyncScheduler; only broadcasts when tick changes)
        this.realtimeSyncTask = MinecraftServer.getSchedulerManager()
                .buildTask(() -> {
                    if (!running || isTimeOverridden()) {
                        return;
                    }
                    setInstanceTimeIfChanged(computeHelsinkiMinecraftTime());
                })
                .repeat(TaskSchedule.tick(200))
                .schedule();
    }

    public void shutdown() {
        this.running = false;
        if (task != null) {
            task.cancel();
            task = null;
        }
        if (realtimeSyncTask != null) {
            realtimeSyncTask.cancel();
            realtimeSyncTask = null;
        }
    }

    // --- Aurora API ---

    public AuroraMode getMode() {
        return auroraMode;
    }

    public int getCurrentTick() {
        return (int) Math.round(currentClockTick);
    }

    public int getIntensityPercent() {
        return (int) Math.round(Math.min(100.0, (currentClockTick / (double) TICK_STORM) * 100.0));
    }

    public void setMode(AuroraMode mode, double transitionSeconds) {
        this.auroraMode = mode;
        if (mode == AuroraMode.CYCLE) {
            this.auroraTransitioning = false;
            this.auroraCycleProgress = currentClockTick / (double) TICK_STORM;
            return;
        }
        double target = resolveTargetAuroraTick();
        startOrSnapAurora(target, transitionSeconds);
    }

    public void setCustomTick(int tick, double transitionSeconds) {
        this.customAuroraTick = Math.max(0, Math.min(TICK_STORM, tick));
        this.auroraMode = AuroraMode.CUSTOM;
        startOrSnapAurora(this.customAuroraTick, transitionSeconds);
    }

    public void startAuroraCycle(double secondsPerCycle) {
        this.auroraCycleSeconds = Math.max(4.0, Math.min(600.0, secondsPerCycle));
        this.auroraMode = AuroraMode.CYCLE;
        this.auroraTransitioning = false;
        this.auroraCycleProgress = 0.0;
        syncAuroraNow();
    }

    private void startOrSnapAurora(double target, double transitionSeconds) {
        int durationTicks = (int) Math.round(Math.max(0.0, transitionSeconds) * 20.0);
        if (durationTicks <= 1) {
            this.auroraTransitioning = false;
            this.currentClockTick = target;
            this.lastSentTick = -1;
            syncAuroraNow();
        } else {
            this.auroraTransitioning = true;
            this.auroraTransStart = this.currentClockTick;
            this.auroraTransTarget = target;
            this.auroraTransElapsed = 0;
            this.auroraTransDuration = durationTicks;
        }
    }

    // --- Time API ---

    public TimeMode getTimeMode() {
        return timeMode;
    }

    public boolean isTimeOverridden() {
        return timeMode != TimeMode.REALTIME || timeTransitioning;
    }

    public long getCurrentLobbyTimeMod24k() {
        long t = activeInstance().getTime();
        return t >= 0 ? (t % 24_000L) : -1L;
    }

    public void setWorldTime(long targetTick, double transitionSeconds) {
        long normalizedTarget = ((targetTick % 24_000L) + 24_000L) % 24_000L;
        double start = Math.max(0L, activeInstance().getTime()) % 24_000L;

        this.timeMode = TimeMode.FIXED;
        this.fixedWorldTime = normalizedTarget;
        this.timeTransitionReturningToRealtime = false;

        int durationTicks = (int) Math.round(Math.max(0.0, transitionSeconds) * 20.0);
        if (durationTicks <= 1) {
            this.timeTransitioning = false;
            this.currentWorldTime = normalizedTarget;
            activeInstance().setTime(normalizedTarget);
            if (auroraMode == AuroraMode.AUTO) {
                this.currentClockTick = computeAutoNightTick();
            }
            syncAuroraNow();
        } else {
            double forwardDelta = ((normalizedTarget - start) % 24_000.0 + 24_000.0) % 24_000.0;
            this.timeTransitioning = true;
            this.timeTransStart = start;
            this.timeTransDelta = forwardDelta;
            this.timeTransElapsed = 0;
            this.timeTransDuration = durationTicks;
        }
    }

    public void setRealtime(double transitionSeconds) {
        long realNow = computeHelsinkiMinecraftTime();
        double start = Math.max(0L, activeInstance().getTime()) % 24_000L;

        int durationTicks = (int) Math.round(Math.max(0.0, transitionSeconds) * 20.0);
        if (durationTicks <= 1) {
            this.timeTransitioning = false;
            this.timeTransitionReturningToRealtime = false;
            this.timeMode = TimeMode.REALTIME;
            this.currentWorldTime = realNow;
            activeInstance().setTime(realNow);
            if (auroraMode == AuroraMode.AUTO) {
                this.currentClockTick = computeAutoNightTick();
            }
            syncAuroraNow();
        } else {
            double forwardDelta = ((realNow - start) % 24_000.0 + 24_000.0) % 24_000.0;
            this.timeMode = TimeMode.FIXED;
            this.fixedWorldTime = realNow;
            this.timeTransitionReturningToRealtime = true;
            this.timeTransitioning = true;
            this.timeTransStart = start;
            this.timeTransDelta = forwardDelta;
            this.timeTransElapsed = 0;
            this.timeTransDuration = durationTicks;
        }
    }

    public void startTimeCycle(double secondsPerDay) {
        this.currentWorldTime = Math.max(0L, activeInstance().getTime()) % 24_000L;
        this.timeCycleSecondsPerDay = Math.max(5.0, Math.min(600.0, secondsPerDay));
        this.timeMode = TimeMode.CYCLE;
        this.timeTransitioning = false;
        this.timeTransitionReturningToRealtime = false;
    }

    public static long computeHelsinkiMinecraftTime() {
        ZonedDateTime now = ZonedDateTime.now(HELSINKI_ZONE);
        long time = (1000L * now.getHour()) + (16L * now.getMinute()) - 6000L;
        if (time < 0) {
            time += 24_000L;
        }
        return time % 24_000L;
    }

    private Month getCachedHelsinkiMonth() {
        long nowMs = System.currentTimeMillis();
        Month cached = this.cachedHelsinkiMonth;
        if (cached != null && (nowMs - cachedMonthAtMs) < MONTH_CACHE_MS) {
            return cached;
        }
        cached = ZonedDateTime.now(HELSINKI_ZONE).getMonth();
        this.cachedHelsinkiMonth = cached;
        this.cachedMonthAtMs = nowMs;
        return cached;
    }

    // --- Main Tick Loop ---

    private void tick() {
        if (!running) {
            return;
        }
        tickCounter++;

        // Fast-path when idling in default REALTIME + steady aurora mode (runs only at 1 Hz instead of 20 Hz)
        if (timeMode == TimeMode.REALTIME && !timeTransitioning
                && !auroraTransitioning && auroraMode != AuroraMode.CYCLE) {
            if ((tickCounter % 20) == 0) {
                tickAurora(20);
            }
            return;
        }

        boolean timeActive = tickWorldTime();
        boolean fastAurora = auroraTransitioning || auroraMode == AuroraMode.CYCLE || timeActive;
        int auroraInterval = fastAurora ? 2 : 20;
        if (tickCounter % auroraInterval == 0) {
            tickAurora(auroraInterval);
        }
    }

    private boolean tickWorldTime() {
        if (timeTransitioning) {
            timeTransElapsed++;
            double frac = smoothstep((double) timeTransElapsed / (double) timeTransDuration);
            currentWorldTime = (timeTransStart + timeTransDelta * frac) % 24_000.0;
            activeInstance().setTime((long) Math.round(currentWorldTime) % 24_000L);

            if (timeTransElapsed >= timeTransDuration) {
                timeTransitioning = false;
                if (timeTransitionReturningToRealtime) {
                    timeTransitionReturningToRealtime = false;
                    timeMode = TimeMode.REALTIME;
                    activeInstance().setTime(computeHelsinkiMinecraftTime());
                } else {
                    currentWorldTime = fixedWorldTime;
                    activeInstance().setTime((long) Math.round(fixedWorldTime) % 24_000L);
                }
            }
            return true;
        }

        if (timeMode == TimeMode.CYCLE) {
            double ticksPerServerTick = 24_000.0 / (timeCycleSecondsPerDay * 20.0);
            currentWorldTime = (currentWorldTime + ticksPerServerTick) % 24_000.0;
            activeInstance().setTime((long) Math.floor(currentWorldTime) % 24_000L);
            return true;
        }

        if (timeMode == TimeMode.FIXED) {
            if (tickCounter % 10 == 0) {
                setInstanceTimeIfChanged((long) Math.round(fixedWorldTime) % 24_000L);
            }
            return false;
        }

        return false;
    }

    private void tickAurora(int deltaTicks) {
        double dtSec = deltaTicks / 20.0;
        this.breathePhase += (2.0 * Math.PI) * (dtSec / 240.0);

        if (auroraTransitioning) {
            auroraTransElapsed += deltaTicks;
            double frac = smoothstep((double) auroraTransElapsed / (double) auroraTransDuration);
            currentClockTick = auroraTransStart + (auroraTransTarget - auroraTransStart) * frac;
            if (auroraTransElapsed >= auroraTransDuration) {
                auroraTransitioning = false;
                currentClockTick = auroraTransTarget;
            }
        } else if (auroraMode == AuroraMode.CYCLE) {
            auroraCycleProgress = (auroraCycleProgress + (dtSec / auroraCycleSeconds)) % 1.0;
            double wave = 0.5 - 0.5 * Math.cos(auroraCycleProgress * 2.0 * Math.PI);
            currentClockTick = TICK_STORM * wave;
        } else if (auroraMode == AuroraMode.AUTO) {
            double target = computeAutoNightTick();
            double maxStep = (timeTransitioning || timeMode == TimeMode.CYCLE) ? 180.0 * dtSec : 25.0 * dtSec;
            double delta = target - currentClockTick;
            if (Math.abs(delta) <= maxStep) {
                currentClockTick = target;
            } else {
                currentClockTick += Math.signum(delta) * maxStep;
            }
        } else {
            currentClockTick = resolveTargetAuroraTick();
        }

        syncAuroraNow();
    }

    private void setInstanceTimeIfChanged(long targetTime) {
        Instance inst = activeInstance();
        if (inst.getTime() != targetTime) {
            inst.setTime(targetTime);
        }
    }

    private void syncAuroraNow() {
        int desiredInt = Math.max(0, Math.min(TICK_STORM, (int) Math.round(currentClockTick)));
        if (desiredInt == lastSentTick) {
            return;
        }
        // In slow steady AUTO breathing (4-minute sine wave), batch minor sub-2% deltas so we don't
        // broadcast SetTimePacket to every online player every single second at night.
        boolean steadyAutoBreath = auroraMode == AuroraMode.AUTO
                && !auroraTransitioning
                && !timeTransitioning
                && timeMode != TimeMode.CYCLE;
        if (steadyAutoBreath
                && lastSentTick >= 0
                && desiredInt != TICK_CALM
                && desiredInt != TICK_STORM
                && Math.abs(desiredInt - lastSentTick) < 15) {
            return;
        }
        if (!clockPaused) {
            pauseAuroraClock();
        }
        sendAuroraClockTick(desiredInt);
    }

    private double resolveTargetAuroraTick() {
        return switch (auroraMode) {
            case OFF -> TICK_CALM;
            case SOFT -> TICK_SOFT;
            case NORMAL -> TICK_NORMAL;
            case STORM -> TICK_STORM;
            case CUSTOM -> customAuroraTick;
            case CYCLE -> currentClockTick;
            case AUTO -> computeAutoNightTick();
        };
    }

    private double computeAutoNightTick() {
        long time = Math.max(0L, activeInstance().getTime()) % 24_000L;
        double nightEnv;
        if (time < DUSK_START || time > DAWN_END) {
            nightEnv = 0.0;
        } else if (time < DUSK_END) {
            nightEnv = smoothstep((double) (time - DUSK_START) / (DUSK_END - DUSK_START));
        } else if (time > DAWN_START) {
            nightEnv = smoothstep((double) (DAWN_END - time) / (DAWN_END - DAWN_START));
        } else {
            nightEnv = 1.0;
        }

        if (nightEnv <= 0.001) {
            return TICK_CALM;
        }

        Month month = getCachedHelsinkiMonth();
        boolean winter = month == Month.NOVEMBER || month == Month.DECEMBER
                || month == Month.JANUARY || month == Month.FEBRUARY;

        double wave = 0.5 + 0.5 * Math.sin(breathePhase);
        double minNightTick = winter ? 360.0 : 260.0;
        double maxNightTick = winter ? 850.0 : 660.0;
        double breathingTick = minNightTick + (maxNightTick - minNightTick) * wave;

        return breathingTick * nightEnv;
    }

    private void pauseAuroraClock() {
        try {
            Clock clock = activeInstance().clock(auroraClockKey);
            clock.pause();
            clockPaused = true;
        } catch (Throwable ex) {
            LOGGER.debug("[Atmosphere] Failed to pause aurora clock: {}", ex.getMessage());
        }
    }

    private void sendAuroraClockTick(int tick) {
        try {
            Clock clock = activeInstance().clock(auroraClockKey);
            clock.time(tick);
            lastSentTick = tick;
        } catch (Throwable ex) {
            LOGGER.debug("[Atmosphere] Failed to update aurora clock: {}", ex.getMessage());
        }
    }

    private static double smoothstep(double t) {
        double c = Math.max(0.0, Math.min(1.0, t));
        return c * c * (3.0 - 2.0 * c);
    }
}
