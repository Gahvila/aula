package net.gahvila.aula.rem;

import net.gahvila.aula.config.AulaConfig;
import net.gahvila.aula.general.events.LobbyEvents;
import net.gahvila.aula.world.LobbyRegionManager;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.gahvilacore.minestom.pets.MinestomImpostorPacketBackend;
import net.gahvila.gahvilacore.minestom.pets.MinestomImpostorWorldView;
import net.gahvila.gahvilacore.minestom.pets.MinestomPetHummingManager;
import net.gahvila.gahvilacore.pets.impostor.ImpostorAnimationCadence;
import net.gahvila.gahvilacore.pets.impostor.ImpostorDisplayRig;
import net.gahvila.gahvilacore.pets.impostor.ImpostorModelData;
import net.gahvila.gahvilacore.pets.impostor.ImpostorWorldView;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.sound.SoundStop;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerHand;
import net.minestom.server.entity.metadata.other.InteractionMeta;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventListener;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.entity.EntityAttackEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerEntityInteractEvent;
import net.minestom.server.event.player.PlayerInputEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Manages Rem's lobby presence, stair/slab/snow-aware 3D A* lobby-exploration AI with string-pulled
 * smooth pathing, deterministic cached warm-spot nap seeking (campfires, fireplaces, lanterns,
 * sheltered warm corners), downhill/flat snow sliding, parabolic hops, landmark curiosity, social
 * player visits, crouch-boop reactions, floating speech bubbles, and {@link ImpostorDisplayRig}.
 */
public final class RemLobbyManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemLobbyManager.class);

    public enum State {
        IDLE("idle"),
        IDLE_LONG("idle_long"),
        WALK("walk"),
        SLEEP("sleep"),
        NAP("nap"),
        EMOTE("emote"),
        HEAVY_MELEE("heavy_melee"),
        SLIDE("slide"),
        JUMP("jump"),
        BOOP("boop");

        private final String clipName;

        State(String clipName) {
            this.clipName = clipName;
        }

        public String clipName() {
            return clipName;
        }
    }

    public enum Mood {
        PLAYFUL,
        CURIOUS,
        DROWSY,
        GRUMPY
    }

    public enum HeldItemReaction {
        NONE,
        FOOD,
        PILLOW,
        WEAPON
    }

    private enum ArrivalAction {
        NONE,
        WARM_NAP,
        INSPECT_POI,
        GREET_PLAYER,
        TAG_ALONG,
        AFK_NAP_BUDDY,
        PLAY_DOOR
    }

    public record WarmSpot(Pos standPos, Pos heatSourcePos, int warmthScore, boolean sheltered, String sourceKey) {
    }

    public record InteractableDoor(Pos standPos, Pos doorPos, @Nullable Pos pairedDoorPos) {
    }

    private static final Set<String> VALID_FORCED_ANIMS = Set.of(
            "auto", "idle", "idle_long", "walk", "sleep", "nap", "emote", "heavy_melee", "slide", "jump", "boop"
    );

    /**
     * Authentic Finnish Rem voice lines inspired by Deadlock's Rem (deadlock.wiki/Rem/Voice_lines):
     * sleepy, bluntly honest, pillow-obsessed, curious dream-world visitor looking for home and friends.
     */
    private static final String[] WAKE_QUIPS = {
            "<#9be7ff>*haukotus*</#9be7ff> <white>Hereillä oleminen on raskasta...</white>",
            "<#9be7ff>Mnh...</#9be7ff> <white>Laitoin silmät kiinni vaan hetkeks!</white>",
            "<#a8f0c6>Hui!</#a8f0c6> <white>Tarviin vielä lisää unta...</white>",
            "<#9be7ff>Öh...</#9be7ff> <white>Parasta nukkumisessa on... nukkuminen.</white>",
            "<#9be7ff>*venyttelyä*</#9be7ff> <white>Mä vaan lepäsin vähän...</white>",
            "<#b8c7ff>Hmph!</#b8c7ff> <white>Sänky on pehmee ja ulkomaailma on ilkeä...</white>",
            "<#9be7ff>Ai!</#9be7ff> <white>Oon hereillä! Ehkä...</white>"
    };
    private static final String[] PET_QUIPS = {
            "<#7ee8fa>Mulla on tyyny.</#7ee8fa>",
            "<#ffb7d5>Mä halaan sua!</#ffb7d5>",
            "<#a8f0c6>Me ollaan kavereita!</#a8f0c6>",
            "<#9be7ff>Tää tyyny saa mut tuntemaan olon turvalliseks.</#9be7ff>",
            "<#ffe4a3>Se on mukava... ja vaarallinen!</#ffe4a3>",
            "<#7ee8fa>Mä tykkään mun tyynystä.</#7ee8fa>",
            "<#ffb7d5>Sä saat mut tuntemaan olon turvalliseks!</#ffb7d5>",
            "<#a8f0c6>Tyynysodat on kivoja!</#a8f0c6>",
            "<#b8f2ff>En mä nyt kynttilääni heitä, sehän ois hullua!</#b8f2ff>",
            "<#7ee8fa>Yökyläilyt on parhaita!</#7ee8fa>",
            "<#a8f0c6>Mä oon hyvä kaveri, lupaan!</#a8f0c6>"
    };
    private static final String[] BOOP_QUIPS = {
            "<#ffb7d5>*hihitys*</#ffb7d5> <white>Ooh, mä rakastan piilosta!</white>",
            "<#7ee8fa>Pöö!</#7ee8fa> <gray>*pärisyttää kieltä*</gray>",
            "<#ffb7d5>Tuu leikkimään mun kaa!</#ffb7d5>",
            "<#a8f0c6>Ar ar ar!</#a8f0c6> <white>Tyynysota!</white>",
            "<#7ee8fa>*sirkutus*</#7ee8fa> <white>Mä oon liimaa!</white>",
            "<#ffb7d5>Kaverit ikuisesti...</#ffb7d5>",
            "<#9be7ff>Sulla on hassuja unia!</#9be7ff>"
    };
    private static final String[] SLIDE_QUIPS = {
            "<#b8f2ff>Weee! Lähdetään ajelulle!</#b8f2ff>",
            "<#b8f2ff>Ai! Tää on siistiä!</#b8f2ff>",
            "<#b8f2ff>Jee! Mä oon pysäyttämätön!</#b8f2ff>",
            "<#b8f2ff>Huii! Kato miten nopeesti mä meen!</#b8f2ff>",
            "<#b8f2ff>Tyynyllä liukuminen on parasta!</#b8f2ff>"
    };
    private static final String[] FIRE_NAP_QUIPS = {
            "<#ffe4a3>Päikkäriaika... zZz</#ffe4a3>",
            "<#ffd280>Laitan silmät kiinni vaan ihan hetkeks... zZz</#ffd280>",
            "<#ffe4a3>Kauniita unia... zZz</#ffe4a3>",
            "<#ffd280>Hyvää yötä... zZz</#ffd280>",
            "<#ffe4a3>Täällä on mukavaa... ulkona on kylmää... zZz</#ffe4a3>",
            "<#ffd280>Tää paikka tuntuu turvalliselta... zZz</#ffd280>"
    };
    private static final String[] BALLOON_NAP_QUIPS = {
            "<#b8c7ff>Päikkäriaika!</#b8c7ff> <gray>*haukotus*</gray>",
            "<#9be7ff>Kaikkien pitäis ottaa enemmän päikkäreitä...</#9be7ff>",
            "<#b8c7ff>Shhh... nyt nukutaan...</#b8c7ff>",
            "<#9be7ff>Nukkumaanmenoaika... zZz</#9be7ff>",
            "<#b8c7ff>Ihmiset ei voi olla ilkeitä kun ne nukkuu...</#b8c7ff>",
            "<#9be7ff>Mä oon paras... nukkumisessa... zZz</#9be7ff>"
    };
    private static final String[] SLEEP_TALK_QUIPS = {
            "<#b8c7ff>zZz...</#b8c7ff>",
            "<#9be7ff>*kuorsaus*</#9be7ff> <gray>zZz...</gray>",
            "<#b8c7ff>Niin paljon värejä... zZz</#b8c7ff>",
            "<#b8c7ff>Joulupukki jätti sulle lahjan... zZz</#b8c7ff>",
            "<#b8c7ff>Kirjat on kivoja... zZz</#b8c7ff>",
            "<#b8c7ff>Seinä on niin kiiltävä... zZz</#b8c7ff>",
            "<#b8c7ff>Mä rakensin lelun... zZz</#b8c7ff>",
            "<#b8c7ff>Näkeeköhän kissat unia... zZz</#b8c7ff>",
            "<#b8c7ff>Eka mä nukun... sit mä nukun lisää... zZz</#b8c7ff>"
    };
    private static final String[] INSPECT_QUIPS = {
            "<#ffe4a3>Kiiltävää!</#ffe4a3>",
            "<#a8f0c6>Ooh, mä löysin jotain!</#a8f0c6>",
            "<#e6f7ff>Siistiä!</#e6f7ff>",
            "<#ffe4a3>Täällä on niiin iso maailma!</#ffe4a3>",
            "<#9be7ff>Voiskohan tässä ottaa päikkärit...?</#9be7ff>",
            "<#ffe4a3>Haluisin karkkia... tai uuden tyynyn.</#ffe4a3>",
            "<#a8f0c6>Kukahan jätti tän tänne?</#a8f0c6>"
    };
    private static final String[] GREET_QUIPS = {
            "<#7ee8fa>Vau, sä oot pitkä!</#7ee8fa>",
            "<#9be7ff>Mistä sä näet unia?</#9be7ff>",
            "<#a8f0c6>Mä tykkään päikkäreistä. Tykkäätkö sä?</#a8f0c6>",
            "<#e6f7ff>Voidaanko hengailla?</#e6f7ff>",
            "<#ffe4a3>Onko totta et isot ihmiset ei ota päikkäreitä?</#ffe4a3>",
            "<#9be7ff>Autatko mut löytämään kotiin?</#9be7ff>",
            "<#a8f0c6>Haluutko tavata mun pikkukaverit?</#a8f0c6>",
            "<#7ee8fa>Onks kukaan muu menossa päikkäreille?</#7ee8fa>",
            "<#ffb7d5>Ihmiset on kiukkusia kun ne on väsyneitä.</#ffb7d5>",
            "<#e6f7ff>Saaks sun unissa käydä kylässä?</#e6f7ff>"
    };
    private static final String[] IDLE_MUSE_QUIPS = {
            "<#9be7ff>Mun pitäis löytää kotiin...</#9be7ff>",
            "<#e6f7ff>Mulle ei kyl kannata antaa vastuuta.</#e6f7ff>",
            "<#9be7ff>Jos torkkuu nii hävii? Mä torkun koko ajan ja kato mua!</#9be7ff>",
            "<#a8f0c6>Mulla on pikkukavereita! Ne on söpöjä ja ne auttaa.</#a8f0c6>",
            "<#ffe4a3>Eka mä autan, sit mä nukun... ehkä vaan nukun.</#ffe4a3>",
            "<#9be7ff>Hereillä oleminen on raskasta!</#9be7ff>",
            "<#e6f7ff>Pitäisköhän rikkoo säästöpossu...</#e6f7ff>"
    };
    private static final String[] BUMP_QUIPS = {
            "<#ffb7d5>Hei! Älä astu mun päälle!</#ffb7d5>",
            "<#ffe4a3>Tyynyllä päähän!</#ffe4a3>",
            "<#ffb7d5>Älä koske muhun!</#ffb7d5>",
            "<#9be7ff>Se on pehmee mulle, mut ei sulle!</#9be7ff>",
            "<#ffb7d5>Pysy kauempana!</#ffb7d5>",
            "<#ffe4a3>Tyynysota! Ota koppi!</#ffe4a3>",
            "<#b8c7ff>Hmph! Et oo kiva.</#b8c7ff>"
    };
    private static final String[] FRIEND_QUIPS = {
            "<#7ee8fa>Oota mua!</#7ee8fa>",
            "<#a8f0c6>Mä tuun sun mukana!</#a8f0c6>",
            "<#ffb7d5>Me ollaan parhaat kaverit!</#ffb7d5>",
            "<#ffe4a3>Minne me mennään seuraavaks?</#ffe4a3>",
            "<#9be7ff>Kiva hengailla sun kaa!</#9be7ff>"
    };
    private static final String[] GRUDGE_QUIPS = {
            "<#ffb7d5>Hmph! Mä muistan vielä ton...</#ffb7d5>",
            "<#b8c7ff>Et oo kiva. Pysy siellä.</#b8c7ff>",
            "<#ffb7d5>Mua ei saa lyödä!</#ffb7d5>",
            "<#b8c7ff>Silmä kovana... tyyny on valmiina.</#b8c7ff>"
    };
    private static final String[] MAKEUP_QUIPS = {
            "<#ffb7d5>Okei... saat anteeks. Mut älä enää lyö!</#ffb7d5>",
            "<#a8f0c6>Hmph... no hyvä on, ollaan taas kavereita!</#a8f0c6>",
            "<#ffe4a3>Noh... sä oot sitkin ihan kiva.</#ffe4a3>"
    };
    private static final String[] DODGE_QUIPS = {
            "<#7ee8fa>Häh, sä väistit?!</#7ee8fa>",
            "<#ffe4a3>Okei, oot nopee!</#ffe4a3>",
            "<#ffb7d5>Hei, ei noin saa väistää!</#ffb7d5>",
            "<#a8f0c6>Vau, hyvä väistö! Ens kerralla osun!</#a8f0c6>"
    };
    private static final String[] JUMP_MIRROR_QUIPS = {
            "<#7ee8fa>Boing!</#7ee8fa>",
            "<#a8f0c6>Mäkin osaan hyppiä!</#a8f0c6>",
            "<#ffe4a3>Hop! Taas!</#ffe4a3>"
    };
    private static final String[] STARTLE_QUIPS = {
            "<#ffb7d5>Hui! Älä säikytä!</#ffb7d5>",
            "<#ffe4a3>Varo! Melkein törmäsit!</#ffe4a3>",
            "<#7ee8fa>Vau, hidasta vähän!</#7ee8fa>"
    };
    private static final String[] AFK_NAP_QUIPS = {
            "<#b8c7ff>Sä oot ihan paikallaan... mäkin otan päikkärit tässä. zZz</#b8c7ff>",
            "<#ffe4a3>Hyvä unikaveri... zZz</#ffe4a3>",
            "<#9be7ff>Pysy vaan siinä, tää on mukava paikka... zZz</#9be7ff>"
    };
    private static final String[] PVP_SPECTATE_QUIPS = {
            "<#ffe4a3>Oho, tyynysota?!</#ffe4a3>",
            "<#ffb7d5>Ihmiset on kiukkusia kun ne on väsyneitä...</#ffb7d5>",
            "<#7ee8fa>Vau, kova isku!</#7ee8fa>",
            "<#a8f0c6>Hei, ottakaa iisisti! Päikkärit auttaa!</#a8f0c6>"
    };
    private static final String[] FOOD_ITEM_QUIPS = {
            "<#ffe4a3>Ooh, tuoksuu hyvältä! Saanko palan?</#ffe4a3>",
            "<#a8f0c6>Haluisin karkkia... tai keksin!</#a8f0c6>",
            "<#ffe4a3>Onks toi mulle?! <gray>*nuuh*</gray></#ffe4a3>"
    };
    private static final String[] PILLOW_ITEM_QUIPS = {
            "<#9be7ff>Ooh! Uusi tyyny?!</#9be7ff>",
            "<#e6f7ff>Toi näyttää niiin pehmeeltä!</#e6f7ff>",
            "<#b8c7ff>Saaks tos ottaa päikkärit?</#b8c7ff>"
    };
    private static final String[] WEAPON_ITEM_QUIPS = {
            "<#ffb7d5>Hei, älä heiluta tota...</#ffb7d5>",
            "<#ffe4a3>Tyyny on paljon turvallisempi ase!</#ffe4a3>",
            "<#ffb7d5>Hui, laita toi pois!</#ffb7d5>"
    };
    private static final String[] DROWSY_YAWN_QUIPS = {
            "<#b8c7ff><gray>*haukotus*</gray> ... jalat väsyy...</#b8c7ff>",
            "<#9be7ff>Nyt alkaa kyl väsyttää...</#9be7ff>",
            "<#ffe4a3>Missähän olis lämmin paikka...</#ffe4a3>"
    };
    private static final String[] DOOR_PLAY_QUIPS = {
            "<#7ee8fa>Kukkuu!</#7ee8fa>",
            "<#ffe4a3>Auki... kiinni... auki... kiinni!</#ffe4a3>",
            "<#a8f0c6>Hihi, tää ovi pitää kivaa ääntä!</#a8f0c6>",
            "<#ffb7d5>Kop kop! Onks täällä ketään?</#ffb7d5>",
            "<#9be7ff>Mä vaan testaan toimiiks tää ovi!</#9be7ff>"
    };
    private static final String[] DOOR_PEEK_QUIPS = {
            "<#7ee8fa>Kukkuu! Kuka sieltä tuli?</#7ee8fa>",
            "<#ffe4a3>Kop kop!</#ffe4a3>",
            "<#a8f0c6>Ooh, ovi aukes!</#a8f0c6>"
    };
    private static final String[] HUM_QUIPS = {
            "<#7ee8fa>♪ Hmm-hmm-hmmm... ♪</#7ee8fa>",
            "<#a8f0c6>♪ *viheltelyä* ♪</#a8f0c6>",
            "<#ffe4a3>♪ Tää biisi soi mun päässä... ♪</#ffe4a3>",
            "<#9be7ff>♪ Laa-la-laa... ♪</#9be7ff>"
    };

    private static final class PlayerMemory {
        int affinity = 0;
        long grudgeUntilMs = 0L;
        long lastMovedMs = 0L;
        @Nullable Pos lastSeenPos = null;
        long lastItemReactMs = 0L;
        long lastGrudgeGlareMs = 0L;
    }

    private static final class ScheduledSound {
        int ticksRemaining;
        final SoundEvent sound;
        final float volume;
        final float pitch;
        final double yOffset;
        final boolean stop;

        ScheduledSound(int delayTicks, SoundEvent sound, float volume, float pitch, double yOffset, boolean stop) {
            this.ticksRemaining = delayTicks;
            this.sound = sound;
            this.volume = volume;
            this.pitch = pitch;
            this.yOffset = yOffset;
            this.stop = stop;
        }
    }

    private static final int ASTAR_MAX_EXPANSIONS = 750;
    private static final int RECENT_SECTOR_MEMORY = 16;
    private static final int[][] DIRS_8 = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    private final Path dataFolder;
    private final Path configPath;
    private final AulaConfig serverConfig;
    private final Supplier<@Nullable InstanceContainer> instanceSupplier;
    private final @Nullable LobbyRegionManager regionManager;
    private final @Nullable GahvilaCoreMinestom core;
    private final MinestomPetHummingManager hummingManager;

    private RemConfig config;
    private @Nullable ImpostorModelData model;
    private @Nullable ImpostorDisplayRig rig;
    private @Nullable InstanceContainer cachedWrappedInstance;
    private @Nullable ImpostorWorldView cachedWorldView;
    private @Nullable Entity hitboxEntity;
    private @Nullable Task tickTask;

    private Pos homePos;
    private Pos currentPos;
    private float currentYawDeg = 0.0f;
    private State state = State.IDLE;
    private int stateTicksLeft = 65;
    private float animTimeSeconds = 0.0f;
    private int hitboxSyncTick = 0;
    private int particleTick = 0;
    private long lastInteractionMs = 0L;
    private long lastBoopMs = 0L;
    private long lastPlayerVisitMs = 0L;
    private long lastSlideQuipMs = 0L;
    private long lastIdleMuseMs = 0L;
    private int footstepTick = 0;
    private int slideLoopTick = 0;
    private int sleepSnoreTicksLeft = 110;
    private int candleAmbientTicksLeft = 160;
    private @Nullable String lastSpokenQuip = null;
    private final List<ScheduledSound> soundQueue = new ArrayList<>();

    // A* multi-waypoint navigation state
    private final Deque<Pos> waypoints = new ArrayDeque<>();
    private ArrivalAction arrivalAction = ArrivalAction.NONE;
    private @Nullable Pos inspectLookTarget = null;
    private @Nullable WarmSpot targetWarmSpot = null;
    private @Nullable WarmSpot lastNappedWarmSpot = null;
    private @Nullable UUID visitPlayerUuid = null;
    private int exploreLegsBeforeRest = 3;

    // Cached warm nap spots discovered across the loaded lobby
    private final List<WarmSpot> warmSpots = new ArrayList<>();
    private boolean warmSpotsScanned = false;

    // Anti-stuck progress tracker
    private Pos stuckCheckPos = Pos.ZERO;
    private int stuckCheckTicks = 0;

    // Rolling memory of recently explored 6x6 lobby sectors
    private final Deque<Long> recentSectors = new ArrayDeque<>();
    private final Set<Long> recentSectorSet = new HashSet<>();

    // Parabolic hop state (for +1 steps, ledges, and playful hops)
    private int hopTicksTotal = 0;
    private int hopTicksLeft = 0;
    private Pos hopStartPos = Pos.ZERO;
    private Pos hopEndPos = Pos.ZERO;
    private double hopArcHeight = 0.38;
    private State hopResumeState = State.WALK;

    // Double-sneak crouch-boop, player soft-collision & Stage 2 Deadlock Heavy Melee state
    private final Map<UUID, Long> lastSneakTapMs = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> crowdingTicks = new ConcurrentHashMap<>();
    private long lastPillowBopMs = 0L;
    private long lastPunchSqueakMs = 0L;
    private int collisionTick = 0;
    private int heavyMeleeTick = 0;
    private double heavyMeleeDirX = 0.0;
    private double heavyMeleeDirZ = 1.0;
    private @Nullable UUID heavyMeleeTargetUuid = null;
    private boolean heavyMeleeHitAnyone = false;

    // Expressive personality state: sleepiness/mood cycle, social memory, AFK nap buddy & live reactions
    private final Map<UUID, PlayerMemory> playerMemories = new ConcurrentHashMap<>();
    private float sleepiness = 22.0f; // 0 = wide awake/playful, 100 = super sleepy
    private @Nullable UUID bestFriendUuid = null;
    private @Nullable String bestFriendName = null;
    private long bestFriendUntilMs = 0L;
    private @Nullable UUID afkNapTargetUuid = null;
    private int moodUpdateTick = 0;
    private int socialScanTick = 0;
    private int attentiveTrackTick = 0;
    private int inspectDoubleTakeTicks = 0;
    private float inspectBaseYawDeg = 0.0f;
    private long lastJumpMirrorMs = 0L;
    private long lastStartleMs = 0L;
    private long lastPvpSpectateMs = 0L;
    private long lastWelcomeMs = 0L;
    private long lastDrowsyYawnMs = 0L;
    private long lastFriendTagQuipMs = 0L;

    // Player-permitted interactive door discovery, walk-through open/close & playful door-fidgeting
    private final List<InteractableDoor> interactableDoors = new ArrayList<>();
    private @Nullable Pos recentlyOpenedDoorPos = null;
    private int doorCloseTimerTicks = 0;
    private boolean shouldCloseOpenedDoor = false;
    private @Nullable InteractableDoor targetPlayDoor = null;
    private @Nullable InteractableDoor activePlayDoor = null;
    private int doorPlayTogglesLeft = 0;
    private int doorPlayNextToggleTicks = 0;
    private boolean doorPlayOriginalOpen = false;
    private boolean doorPlayUsePaired = false;
    private long lastDoorPlayMs = 0L;
    private long lastDoorReactionMs = 0L;
    private int humSyncTick = 0;
    private int nextSpontaneousHumTicksLeft = 480;

    public RemLobbyManager(
            Path dataFolder,
            AulaConfig serverConfig,
            Supplier<@Nullable InstanceContainer> instanceSupplier
    ) {
        this(dataFolder, serverConfig, instanceSupplier, null, null);
    }

    public RemLobbyManager(
            Path dataFolder,
            AulaConfig serverConfig,
            Supplier<@Nullable InstanceContainer> instanceSupplier,
            @Nullable LobbyRegionManager regionManager
    ) {
        this(dataFolder, serverConfig, instanceSupplier, regionManager, null);
    }

    public RemLobbyManager(
            Path dataFolder,
            AulaConfig serverConfig,
            Supplier<@Nullable InstanceContainer> instanceSupplier,
            @Nullable LobbyRegionManager regionManager,
            @Nullable GahvilaCoreMinestom core
    ) {
        this.dataFolder = dataFolder;
        this.configPath = dataFolder.resolve("rem.json");
        this.serverConfig = serverConfig;
        this.instanceSupplier = instanceSupplier;
        this.regionManager = regionManager;
        this.core = core;
        this.hummingManager = core != null
                ? core.getImpostorApi().createRemHummingManager(dataFolder)
                : MinestomPetHummingManager.forRem(dataFolder, null);
        this.config = RemConfig.loadOrCreate(this.configPath, serverConfig);
        this.homePos = new Pos(config.homeX, config.homeY, config.homeZ);
        this.currentPos = this.homePos;
        this.stuckCheckPos = this.homePos;
    }

    public void start() {
        this.model = core != null
                ? core.getImpostorApi().loadDefaultRemModel(dataFolder)
                : ImpostorModelData.loadDefaultRem(dataFolder);
        if (this.model == null) {
            return;
        }
        this.rig = core != null
                ? core.getImpostorApi().createRig(this.model)
                : new ImpostorDisplayRig(this.model, new MinestomImpostorPacketBackend());

        InstanceContainer instance = instanceSupplier.get();
        if (instance != null) {
            Pos snapped = snapToFloor(instance, homePos);
            this.homePos = snapped;
            this.currentPos = snapped;
            this.stuckCheckPos = snapped;
            markSectorVisited(snapped);
            scanWarmSpots(instance);
            syncHitboxInstance(instance);
        }

        if (tickTask != null) {
            tickTask.cancel();
        }
        tickTask = MinecraftServer.getSchedulerManager()
                .buildTask(this::tick)
                .repeat(TaskSchedule.tick(1))
                .schedule();
    }

    public void register(EventNode<Event> events) {
        events.addListener(EventListener.of(PlayerDisconnectEvent.class, event -> {
            UUID id = event.getPlayer().getUuid();
            lastSneakTapMs.remove(id);
            crowdingTicks.remove(id);
            playerMemories.remove(id);
            if (id.equals(visitPlayerUuid)) {
                visitPlayerUuid = null;
            }
            if (id.equals(heavyMeleeTargetUuid)) {
                heavyMeleeTargetUuid = null;
            }
            if (id.equals(bestFriendUuid)) {
                bestFriendUuid = null;
                bestFriendName = null;
                bestFriendUntilMs = 0L;
            }
            if (id.equals(afkNapTargetUuid)) {
                afkNapTargetUuid = null;
            }
            hummingManager.removeListener(id);
            if (rig != null) {
                rig.removeViewer(id);
            }
        }));

        events.addListener(EventListener.of(PlayerSpawnEvent.class, event -> {
            if (event.isFirstSpawn()) {
                onPlayerFirstSpawn(event.getPlayer());
            }
        }));

        events.addListener(EventListener.of(PlayerEntityInteractEvent.class, event -> {
            if (hitboxEntity != null && event.getTarget() == hitboxEntity && event.getHand() == PlayerHand.MAIN) {
                onPlayerInteract(event.getPlayer());
            }
        }));

        events.addListener(EventListener.of(EntityAttackEvent.class, event -> {
            if (hitboxEntity != null && event.getTarget() == hitboxEntity && event.getEntity() instanceof Player attacker) {
                onPlayerPunch(attacker);
            }
        }));

        events.addListener(EventListener.of(PlayerInputEvent.class, event -> {
            if (event.hasPressedShiftKey()) {
                onPlayerSneakTap(event.getPlayer());
            }
            if (event.hasPressedJumpKey()) {
                onPlayerJumpNearRem(event.getPlayer());
            }
        }));
    }

    public void onInstanceSwapped(@Nullable InstanceContainer newInstance) {
        clearNavigation();
        clearHop();
        clearHeavyMelee();
        clearDoorPlay();
        hummingManager.stop();
        recentlyOpenedDoorPos = null;
        doorCloseTimerTicks = 0;
        inspectDoubleTakeTicks = 0;
        soundQueue.clear();
        crowdingTicks.clear();
        playerMemories.clear();
        bestFriendUuid = null;
        bestFriendName = null;
        bestFriendUntilMs = 0L;
        afkNapTargetUuid = null;
        recentSectors.clear();
        recentSectorSet.clear();
        warmSpots.clear();
        interactableDoors.clear();
        warmSpotsScanned = false;
        lastNappedWarmSpot = null;
        if (rig != null) {
            rig.despawnAll();
        }
        if (newInstance == null || model == null) {
            removeHitbox();
            return;
        }
        Pos snapped = snapToFloor(newInstance, homePos);
        this.homePos = snapped;
        this.currentPos = snapped;
        this.stuckCheckPos = snapped;
        markSectorVisited(snapped);
        scanWarmSpots(newInstance);
        this.state = State.IDLE;
        this.stateTicksLeft = 65;
        this.animTimeSeconds = 0.0f;
        syncHitboxInstance(newInstance);
    }

    public void reload() {
        this.config = RemConfig.loadOrCreate(configPath, serverConfig);
        this.homePos = new Pos(config.homeX, config.homeY, config.homeZ);
        InstanceContainer instance = instanceSupplier.get();
        if (instance != null) {
            this.homePos = snapToFloor(instance, this.homePos);
            scanWarmSpots(instance);
        } else {
            warmSpots.clear();
            interactableDoors.clear();
            warmSpotsScanned = false;
        }
        this.currentPos = this.homePos;
        this.stuckCheckPos = this.homePos;
        clearNavigation();
        clearHop();
        clearHeavyMelee();
        clearDoorPlay();
        hummingManager.reloadSongs();
        recentlyOpenedDoorPos = null;
        if (rig != null) {
            rig.clearSpeechBubble(config);
            rig.invalidateCache();
            if (!config.enabled) {
                rig.despawnAll();
            }
        }
        if (!config.enabled) {
            removeHitbox();
        } else if (instance != null) {
            syncHitboxInstance(instance);
        }
    }

    public void shutdown() {
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        if (rig != null) {
            rig.despawnAll();
        }
        removeHitbox();
        clearHeavyMelee();
        clearDoorPlay();
        hummingManager.stop();
        recentlyOpenedDoorPos = null;
        lastSneakTapMs.clear();
        crowdingTicks.clear();
        playerMemories.clear();
        bestFriendUuid = null;
        bestFriendName = null;
        bestFriendUntilMs = 0L;
        afkNapTargetUuid = null;
        soundQueue.clear();
    }

    public RemConfig getConfig() {
        return config;
    }

    public @Nullable ImpostorModelData getModel() {
        return model;
    }

    public Pos getCurrentPos() {
        return currentPos;
    }

    public State getState() {
        return state;
    }

    public float getSleepiness() {
        return sleepiness;
    }

    public @Nullable String getBestFriendName() {
        return (bestFriendUuid != null && System.currentTimeMillis() < bestFriendUntilMs) ? bestFriendName : null;
    }

    public Mood getMood() {
        long now = System.currentTimeMillis();
        if (hasActiveGrudge(now)) {
            return Mood.GRUMPY;
        }
        if (sleepiness >= 70.0f) {
            return Mood.DROWSY;
        }
        if (sleepiness <= 35.0f || (bestFriendUuid != null && now < bestFriendUntilMs)) {
            return Mood.PLAYFUL;
        }
        return Mood.CURIOUS;
    }

    /**
     * Classifies a Minecraft material key (without namespace, e.g. {@code "cookie"}, {@code "white_wool"},
     * {@code "diamond_sword"}) into Rem's held-item reaction category.
     */
    public static HeldItemReaction classifyHeldItem(@Nullable String materialKey) {
        if (materialKey == null || materialKey.isEmpty() || materialKey.equals("air")) {
            return HeldItemReaction.NONE;
        }
        String k = materialKey.toLowerCase(Locale.ROOT);
        if (k.equals("cookie") || k.equals("cake") || k.equals("pumpkin_pie")
                || k.equals("sweet_berries") || k.equals("glow_berries") || k.equals("honey_bottle")
                || k.equals("apple") || k.equals("golden_apple") || k.equals("enchanted_golden_apple")
                || k.equals("bread") || k.equals("melon_slice") || k.equals("golden_carrot")
                || k.startsWith("cooked_") || k.equals("mushroom_stew") || k.equals("rabbit_stew")) {
            return HeldItemReaction.FOOD;
        }
        if (k.endsWith("_wool") || k.endsWith("_bed") || k.equals("feather")
                || k.endsWith("_carpet") || k.equals("moss_block") || k.equals("moss_carpet")) {
            return HeldItemReaction.PILLOW;
        }
        if (k.endsWith("_sword") || k.endsWith("_axe") || k.equals("mace")
                || k.equals("trident") || k.equals("bow") || k.equals("crossbow")) {
            return HeldItemReaction.WEAPON;
        }
        return HeldItemReaction.NONE;
    }

    public int getWarmSpotCount() {
        return warmSpots.size();
    }

    public int getInteractableDoorCount() {
        return interactableDoors.size();
    }

    public List<String> getHumSongNames() {
        return hummingManager.getSongNames();
    }

    public int getHumSongCount() {
        return hummingManager.getSongCount();
    }

    public @Nullable String getActiveHumSongName() {
        return hummingManager.getActiveSongName();
    }

    public Path getHumSongsDir() {
        return hummingManager.getSongsDir();
    }

    public boolean isHumming() {
        return hummingManager.isPlaying();
    }

    public @Nullable MinestomPetHummingManager.HumSong findHumSong(@Nullable String query) {
        return hummingManager.findSong(query);
    }

    /**
     * Makes Rem immediately start whistling/humming a specific song (or random if {@code query} is
     * {@code null}/blank/{@code "random"}) from {@code data/rem_songs/} using GahvilaCore's GMUS player.
     */
    public @Nullable MinestomPetHummingManager.HumSong triggerWhistle(@Nullable String query) {
        if (!config.enabled || !config.soundsEnabled) {
            return null;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null) {
            return null;
        }
        // Gently wake Rem up if he was curled up asleep when asked to whistle on demand
        if ("auto".equals(config.forcedAnimation) && (state == State.SLEEP || state == State.NAP)) {
            transitionTo(State.IDLE, 120);
        }
        boolean preferCozy = (getMood() == Mood.DROWSY);
        MinestomPetHummingManager.HumSong started = hummingManager.playSong(
                query,
                instance,
                instanceSupplier::get,
                this::getMouthPos,
                preferCozy
        );
        if (started != null) {
            showRandomQuip(HUM_QUIPS, 65, ThreadLocalRandom.current());
            nextSpontaneousHumTicksLeft = ThreadLocalRandom.current().nextInt(1100, 1900);
        }
        return started;
    }

    public boolean stopWhistle() {
        boolean wasPlaying = hummingManager.isPlaying();
        hummingManager.stop();
        return wasPlaying;
    }

    private Pos getMouthPos() {
        return currentPos.add(0.0, 1.15 * config.scale, 0.0);
    }

    /**
     * Exact player-permission parity check: Rem may ONLY interact with non-iron {@code *_door} blocks
     * located inside a region where regular players are allowed to use/interact with them
     * ({@link LobbyRegionManager#isUseOrInteractAllowed(Point)}). Locked/decorative doors and iron doors
     * always return {@code false}.
     */
    public boolean canRemInteractWithDoor(Block block, int bx, int by, int bz) {
        return isPlayerInteractableDoor(block, bx, by, bz, this.regionManager);
    }

    private static boolean isPlayerInteractableDoor(
            Block block, int bx, int by, int bz, @Nullable LobbyRegionManager regions
    ) {
        if (regions == null || block.air()) {
            return false;
        }
        String key = block.key().value();
        if (!LobbyEvents.isToggleableDoor(key)) {
            return false;
        }
        return regions.isUseOrInteractAllowed(new Pos(bx, by, bz));
    }

    /**
     * Opens or closes a player-permitted door (updating both lower and upper halves cleanly and
     * broadcasting the authentic vanilla door sound to all nearby viewers). Returns {@code true}
     * if the door state actually changed.
     */
    public boolean setDoorOpen(InstanceContainer instance, int bx, int by, int bz, boolean wantOpen) {
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
            return false;
        }
        Block block = instance.getBlock(bx, by, bz);
        if (!canRemInteractWithDoor(block, bx, by, bz)) {
            return false;
        }
        boolean currentlyOpen = "true".equals(block.getProperty("open"));
        if (currentlyOpen == wantOpen) {
            return false;
        }
        String key = block.key().value();
        String nextOpen = wantOpen ? "true" : "false";
        instance.setBlock(bx, by, bz, block.withProperty("open", nextOpen));

        // Sync matching upper/lower half of the 2-block door
        String half = block.getProperty("half");
        int otherY = "upper".equals(half) ? by - 1 : by + 1;
        Block other = instance.getBlock(bx, otherY, bz);
        if (other.key().equals(block.key())) {
            instance.setBlock(bx, otherY, bz, other.withProperty("open", nextOpen));
        }

        if (config.soundsEnabled) {
            SoundEvent sound = LobbyEvents.resolveToggleSound(key, wantOpen);
            float pitch = 0.9f + ThreadLocalRandom.current().nextFloat() * 0.1f;
            instance.playSound(
                    Sound.sound(sound, Sound.Source.BLOCK, 1.0f, pitch),
                    bx + 0.5, by + 0.5, bz + 0.5
            );
        }
        return true;
    }

    /** Flips a player-permitted door between open and closed. */
    public boolean toggleDoor(InstanceContainer instance, int bx, int by, int bz) {
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
            return false;
        }
        Block block = instance.getBlock(bx, by, bz);
        if (!canRemInteractWithDoor(block, bx, by, bz)) {
            return false;
        }
        boolean currentlyOpen = "true".equals(block.getProperty("open"));
        return setDoorOpen(instance, bx, by, bz, !currentlyOpen);
    }

    /**
     * Public callback invoked from {@link LobbyEvents} when a player opens or closes an interactable
     * door near Rem — makes him glance curiously toward the door and occasionally say "Kukkuu!" / "Kop kop!".
     */
    public void onNearbyDoorToggled(Player actor, Point doorPos, boolean nowOpen) {
        if (!config.enabled || model == null || !"auto".equals(config.forcedAnimation)) {
            return;
        }
        if (state == State.HEAVY_MELEE || state == State.SLEEP || state == State.NAP || hopTicksLeft > 0) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || actor.getInstance() != instance) {
            return;
        }
        Pos dPos = new Pos(doorPos.blockX() + 0.5, doorPos.blockY(), doorPos.blockZ() + 0.5);
        if (dPos.distanceSquared(currentPos) > 6.5 * 6.5) {
            return;
        }
        long now = System.currentTimeMillis();
        if ((now - lastDoorReactionMs) < 7_000L) {
            return;
        }
        lastDoorReactionMs = now;
        if (state == State.IDLE || state == State.IDLE_LONG) {
            faceToward(dPos);
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            if (nowOpen && rng.nextDouble() < 0.55) {
                showRandomQuip(DOOR_PEEK_QUIPS, 50, rng);
                playRemTalkChirp(instance, rng);
            }
        }
    }

    public int getViewerCount() {
        return rig != null ? rig.viewerCount() : 0;
    }

    public @Nullable ImpostorDisplayRig.Telemetry getTelemetry() {
        return rig != null ? rig.getTelemetry() : null;
    }

    public ImpostorDisplayRig.WorldLight getLastSampledLight() {
        return rig != null ? rig.getLastSampledLight() : ImpostorDisplayRig.WorldLight.FULL;
    }

    public boolean toggleAntiClipPart(String part) {
        String norm = part.trim().toLowerCase(Locale.ROOT);
        boolean res;
        switch (norm) {
            case "walls", "tail", "outer" -> {
                config.antiClipWalls = !config.antiClipWalls;
                res = config.antiClipWalls;
            }
            case "floor", "feet", "lower" -> {
                config.antiClipFloor = !config.antiClipFloor;
                res = config.antiClipFloor;
            }
            case "ceiling", "balloon", "ears", "upper" -> {
                config.antiClipCeiling = !config.antiClipCeiling;
                res = config.antiClipCeiling;
            }
            case "core", "body", "eyes" -> {
                config.antiClipKeepCoreVisible = !config.antiClipKeepCoreVisible;
                res = config.antiClipKeepCoreVisible;
            }
            default -> {
                config.antiClipEnabled = !config.antiClipEnabled;
                res = config.antiClipEnabled;
            }
        }
        config.save(configPath);
        if (rig != null) {
            rig.invalidateCache();
        }
        return res;
    }

    public boolean toggleEnabled() {
        config.enabled = !config.enabled;
        config.save(configPath);
        if (!config.enabled) {
            hummingManager.stop();
            if (rig != null) {
                rig.despawnAll();
            }
            removeHitbox();
        } else {
            InstanceContainer instance = instanceSupplier.get();
            if (instance != null) {
                syncHitboxInstance(instance);
            }
        }
        return config.enabled;
    }

    public boolean toggleDynamicLighting() {
        config.dynamicLighting = !config.dynamicLighting;
        config.save(configPath);
        if (rig != null) {
            rig.invalidateCache();
        }
        return config.dynamicLighting;
    }

    public boolean toggleGroundShadow() {
        config.groundShadow = !config.groundShadow;
        config.save(configPath);
        if (rig != null) {
            rig.invalidateCache();
        }
        return config.groundShadow;
    }

    public boolean toggleSounds() {
        config.soundsEnabled = !config.soundsEnabled;
        config.save(configPath);
        if (!config.soundsEnabled) {
            soundQueue.clear();
            hummingManager.stop();
        }
        return config.soundsEnabled;
    }

    public void setDepthRelief(float depth) {
        config.depthRelief = Math.max(0.0f, Math.min(1.0f, depth));
        config.save(configPath);
        if (rig != null) {
            rig.invalidateCache();
        }
    }

    public void teleportHomeHere(Pos pos) {
        InstanceContainer instance = instanceSupplier.get();
        Pos snapped = instance != null ? snapToFloor(instance, pos) : pos;
        config.useSpawnFallback = false;
        config.homeX = snapped.x();
        config.homeY = snapped.y();
        config.homeZ = snapped.z();
        config.save(configPath);

        clearNavigation();
        clearHop();
        clearHeavyMelee();
        this.homePos = snapped;
        this.currentPos = snapped;
        this.stuckCheckPos = snapped;
        this.currentYawDeg = -snapped.yaw();
        markSectorVisited(snapped);
        if (instance != null) {
            scanWarmSpots(instance);
        }
        this.state = State.IDLE;
        this.stateTicksLeft = 65;
        this.animTimeSeconds = 0.0f;

        if (hitboxEntity != null && instance != null) {
            hitboxEntity.teleport(currentPos);
        }
        if (rig != null) {
            State eff = resolveEffectiveState();
            ImpostorAnimationCadence cadence = toCadence(eff);
            rig.sendAnchorMove(currentPos.x(), currentPos.y(), currentPos.z(), cadence, config, true);
            rig.invalidateCache();
            rig.updateActiveTiers(wrapWorld(instance), eff.clipName(), animTimeSeconds,
                    (float) Math.toRadians(currentYawDeg), cadence, config, true);
        }
    }

    public boolean setForcedAnimation(String mode) {
        String norm = mode.trim().toLowerCase(Locale.ROOT);
        if (!VALID_FORCED_ANIMS.contains(norm)) {
            return false;
        }
        config.forcedAnimation = norm;
        config.save(configPath);
        clearNavigation();
        clearHop();
        clearHeavyMelee();
        this.animTimeSeconds = 0.0f;
        if (rig != null) {
            rig.invalidateCache();
        }
        return true;
    }

    public boolean setForcedLod(String mode) {
        String raw = mode.trim().toLowerCase(Locale.ROOT);
        if (!raw.equals("auto") && !raw.equals("0") && !raw.equals("1") && !raw.equals("2")
                && !raw.equals("high") && !raw.equals("med") && !raw.equals("medium")
                && !raw.equals("low") && !raw.equals("close") && !raw.equals("far")) {
            return false;
        }
        config.forcedLod = RemConfig.normalizeForcedLod(raw);
        config.save(configPath);
        InstanceContainer instance = instanceSupplier.get();
        if (rig != null && instance != null && config.enabled) {
            State eff = resolveEffectiveState();
            rig.syncViewers(wrapWorld(instance), currentPos.x(), currentPos.y(), currentPos.z(), config,
                    eff.clipName(), animTimeSeconds, (float) Math.toRadians(currentYawDeg), toCadence(eff));
        }
        return true;
    }

    public void setScale(float scale) {
        config.scale = Math.max(0.1f, Math.min(5.0f, scale));
        config.save(configPath);
        if (hitboxEntity != null && hitboxEntity.getEntityMeta() instanceof InteractionMeta meta) {
            meta.setWidth(0.9f * config.scale);
            meta.setHeight(1.6f * config.scale);
        }
        if (rig != null) {
            rig.invalidateCache();
        }
    }

    private void onPlayerSneakTap(Player player) {
        if (!config.enabled || !config.boopReactions || model == null || rig == null || state == State.HEAVY_MELEE) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || player.getInstance() != instance) {
            return;
        }
        if (player.getPosition().distanceSquared(currentPos) > 5.0 * 5.0) {
            return;
        }
        long now = System.currentTimeMillis();
        Long prev = lastSneakTapMs.put(player.getUuid(), now);
        if (prev == null || (now - prev) > 1400L || (now - prev) < 80L) {
            return;
        }
        lastSneakTapMs.remove(player.getUuid());
        if (now - lastBoopMs < 3200L) {
            return;
        }
        lastBoopMs = now;

        faceToward(player.getPosition());
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        boolean forgaveGrudge = recordFriendlyInteraction(player, 2, now);
        if ("auto".equals(config.forcedAnimation)) {
            clearHop();
            clearNavigation();
            clearDoorPlay();
            inspectDoubleTakeTicks = 0;
            ImpostorModelData.Clip boopClip = model.clip(State.BOOP.clipName());
            int boopTicks = boopClip != null
                    ? Math.max(18, Math.round(boopClip.durationSeconds() * 20.0f) + 4)
                    : 24;
            transitionTo(State.BOOP, boopTicks);
        }
        showRandomQuip(forgaveGrudge ? MAKEUP_QUIPS : BOOP_QUIPS, 60, rng);
        playRemBoopSfx(instance, rng);
        spawnHeartParticles(instance);
    }

    private void onPlayerInteract(Player player) {
        if (!config.enabled || model == null || state == State.HEAVY_MELEE) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastInteractionMs < 650L) {
            return;
        }
        lastInteractionMs = now;

        faceToward(player.getPosition());
        InstanceContainer instance = instanceSupplier.get();
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        boolean wokeFromRest = false;
        boolean forgaveGrudge = recordFriendlyInteraction(player, 1, now);

        if ("auto".equals(config.forcedAnimation)) {
            clearHop();
            clearNavigation();
            clearDoorPlay();
            inspectDoubleTakeTicks = 0;
            boolean wasResting = (state == State.SLEEP || state == State.NAP);
            if (wasResting) {
                wokeFromRest = true;
                ImpostorModelData.Clip emote = model.clip(State.EMOTE.clipName());
                int emoteTicks = emote != null ? Math.max(16, Math.round(emote.durationSeconds() * 20.0f)) : 18;
                transitionTo(State.EMOTE, emoteTicks);
                showRandomQuip(forgaveGrudge ? MAKEUP_QUIPS : WAKE_QUIPS, 65, rng);
            } else {
                boolean shy = rng.nextBoolean();
                State react = shy ? State.BOOP : State.EMOTE;
                ImpostorModelData.Clip clip = model.clip(react.clipName());
                int reactTicks = clip != null ? Math.max(16, Math.round(clip.durationSeconds() * 20.0f)) : 20;
                transitionTo(react, reactTicks);
                showRandomQuip(forgaveGrudge ? MAKEUP_QUIPS : PET_QUIPS, 60, rng);
            }
        }

        if (instance != null) {
            if (wokeFromRest) {
                playRemWakeSfx(instance, rng);
            } else {
                playRemPetSfx(instance, rng);
            }
            spawnHeartParticles(instance);
        }
    }

    /**
     * Left-clicking / punching Rem plays a soft plushie squish &amp; squeak (even during cooldown),
     * records a playful grudge, and triggers his Deadlock Heavy Melee retaliation!
     */
    private void onPlayerPunch(Player attacker) {
        if (!config.enabled || model == null) {
            return;
        }
        if (attacker.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || attacker.getInstance() != instance) {
            return;
        }

        long now = System.currentTimeMillis();
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        recordPunchGrudge(attacker.getUuid(), now);
        hummingManager.stop();

        // Always give responsive plushie squish + squeak + fluffy puff feedback when punched
        if ((now - lastPunchSqueakMs) >= 220L) {
            lastPunchSqueakMs = now;
            playRemPunchPlushSqueakSfx(instance, rng);
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.CLOUD,
                    false, false,
                    currentPos.x(), currentPos.y() + 0.95 * config.scale, currentPos.z(),
                    0.22f, 0.20f, 0.22f,
                    0.03f, 4
            ));
        }

        if (state == State.HEAVY_MELEE || (now - lastPillowBopMs) <= 2200L) {
            return;
        }
        lastPillowBopMs = now;
        crowdingTicks.put(attacker.getUuid(), 0);

        Pos ap = attacker.getPosition();
        double dx = ap.x() - currentPos.x();
        double dz = ap.z() - currentPos.z();
        double dist = Math.hypot(dx, dz);
        double nx;
        double nz;
        if (dist > 0.08) {
            nx = dx / dist;
            nz = dz / dist;
        } else {
            double rad = Math.toRadians(currentYawDeg);
            nx = Math.sin(rad);
            nz = Math.cos(rad);
        }

        if ("auto".equals(config.forcedAnimation)) {
            startHeavyMelee(instance, attacker, nx, nz);
        } else {
            faceToward(ap);
            showRandomQuip(BUMP_QUIPS, 60, rng);
            playRemHeavyMeleeImpactSfx(instance, rng);
            if (!attacker.isFlying()) {
                attacker.setVelocity(new Vec(nx * 10.5, 5.8, nz * 10.5));
            }
        }
    }

    /** Records a pet/boop: clears any grudge (returning true if forgiven) and promotes to Best Friend at affinity >= 2. */
    private boolean recordFriendlyInteraction(Player player, int boost, long now) {
        PlayerMemory mem = playerMemories.computeIfAbsent(player.getUuid(), k -> new PlayerMemory());
        boolean wasGrumpy = mem.grudgeUntilMs > now;
        mem.grudgeUntilMs = 0L;
        mem.affinity = Math.min(5, Math.max(0, mem.affinity) + boost);
        if (mem.affinity >= 2) {
            bestFriendUuid = player.getUuid();
            bestFriendName = player.getUsername();
            bestFriendUntilMs = now + 150_000L; // ~2.5 minutes of tag-along friendship
        }
        // Friendly petting slightly refreshes Rem's mood/energy
        sleepiness = Math.max(0.0f, sleepiness - 4.0f);
        return wasGrumpy;
    }

    /** Records a punch: sets a ~26s playful grudge and drops Best Friend status if punched by them. */
    private void recordPunchGrudge(UUID attackerId, long now) {
        PlayerMemory mem = playerMemories.computeIfAbsent(attackerId, k -> new PlayerMemory());
        mem.grudgeUntilMs = now + 26_000L;
        mem.affinity = Math.max(-3, mem.affinity - 3);
        if (attackerId.equals(bestFriendUuid)) {
            bestFriendUuid = null;
            bestFriendName = null;
            bestFriendUntilMs = 0L;
        }
        // Getting punched jolts Rem awake!
        sleepiness = Math.max(0.0f, sleepiness - 12.0f);
    }

    private boolean hasActiveGrudge(long now) {
        for (PlayerMemory mem : playerMemories.values()) {
            if (mem.grudgeUntilMs > now) {
                return true;
            }
        }
        return false;
    }

    private boolean isGrudgeAgainst(UUID playerId, long now) {
        PlayerMemory mem = playerMemories.get(playerId);
        return mem != null && mem.grudgeUntilMs > now;
    }

    private static boolean isNight(InstanceContainer instance) {
        long t = Math.floorMod(instance.getTime(), 24_000L);
        return t >= 12_200L && t <= 23_400L;
    }

    /** Welcomes newly joining players spawning near Rem in the lobby. */
    private void onPlayerFirstSpawn(Player player) {
        if (!config.enabled || model == null || !"auto".equals(config.forcedAnimation)) {
            return;
        }
        if (state == State.HEAVY_MELEE || state == State.SLEEP || state == State.NAP || hopTicksLeft > 0) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || player.getInstance() != instance) {
            return;
        }
        if (player.getPosition().distanceSquared(currentPos) > 18.0 * 18.0) {
            return;
        }
        long now = System.currentTimeMillis();
        if ((now - lastWelcomeMs) < 12_000L) {
            return;
        }
        lastWelcomeMs = now;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        faceToward(player.getPosition());
        if (state == State.IDLE || state == State.IDLE_LONG) {
            clearNavigation();
            inspectDoubleTakeTicks = 0;
            transitionTo(State.EMOTE, 20);
        }
        showRandomQuip(GREET_QUIPS, 65, rng);
        playRemGreetSfx(instance, rng);
    }

    /** Mirrors a nearby player's jump with a cheerful in-place bunny-hop + plushie bell jingle! */
    private void onPlayerJumpNearRem(Player player) {
        if (!config.enabled || model == null || !"auto".equals(config.forcedAnimation)) {
            return;
        }
        if ((state != State.IDLE && state != State.IDLE_LONG) || hopTicksLeft > 0) {
            return;
        }
        if (player.getGameMode() == GameMode.SPECTATOR || player.isFlying()) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || player.getInstance() != instance) {
            return;
        }
        if (player.getPosition().distanceSquared(currentPos) > 5.5 * 5.5) {
            return;
        }
        long now = System.currentTimeMillis();
        if (isGrudgeAgainst(player.getUuid(), now) || sleepiness >= 82.0f || (now - lastJumpMirrorMs) < 6_000L) {
            return;
        }
        lastJumpMirrorMs = now;
        inspectDoubleTakeTicks = 0;
        faceToward(player.getPosition());
        startParabolicHop(instance, currentPos, State.IDLE, 0.40);
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (rng.nextDouble() < 0.55) {
            showRandomQuip(JUMP_MIRROR_QUIPS, 45, rng);
        }
    }

    /**
     * Public callback invoked from {@link net.gahvila.aula.general.events.LobbyEvents} when two
     * players slap each other in zero-damage lobby PvP near Rem!
     */
    public void onNearbyPlayerPvp(Player attacker, Player victim) {
        if (!config.enabled || model == null || !"auto".equals(config.forcedAnimation)) {
            return;
        }
        if (state == State.HEAVY_MELEE || hopTicksLeft > 0) {
            return;
        }
        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || attacker.getInstance() != instance || victim.getInstance() != instance) {
            return;
        }
        Pos mid = new Pos(
                0.5 * (attacker.getPosition().x() + victim.getPosition().x()),
                0.5 * (attacker.getPosition().y() + victim.getPosition().y()),
                0.5 * (attacker.getPosition().z() + victim.getPosition().z())
        );
        if (mid.distanceSquared(currentPos) > 10.5 * 10.5) {
            return;
        }
        long now = System.currentTimeMillis();
        if ((now - lastPvpSpectateMs) < 10_000L) {
            return;
        }
        lastPvpSpectateMs = now;

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (state == State.SLEEP || state == State.NAP) {
            // Disturbed lightly by noisy slapping nearby -> sleepy grumble
            showRandomQuip(PVP_SPECTATE_QUIPS, 60, rng);
            return;
        }
        inspectDoubleTakeTicks = 0;
        faceToward(mid);
        if ((state == State.IDLE || state == State.IDLE_LONG) && sleepiness < 65.0f && rng.nextDouble() < 0.65) {
            startParabolicHop(instance, currentPos, State.IDLE, 0.34);
        }
        showRandomQuip(PVP_SPECTATE_QUIPS, 65, rng);
        playRemTalkChirp(instance, rng);
    }

    /**
     * Attempts a tiny walkable hop away from {@code threatPos} (used for sprint startles and
     * cautious reactions to held weapons). Returns true if a safe hop launched.
     */
    private boolean tryStartleHopAway(InstanceContainer instance, Pos threatPos, double hopDist, double arcHeight) {
        double dx = currentPos.x() - threatPos.x();
        double dz = currentPos.z() - threatPos.z();
        double d = Math.hypot(dx, dz);
        double dirX;
        double dirZ;
        if (d > 0.08) {
            dirX = dx / d;
            dirZ = dz / d;
        } else {
            double rad = Math.toRadians(currentYawDeg);
            dirX = -Math.sin(rad);
            dirZ = -Math.cos(rad);
        }
        double hx = currentPos.x() + dirX * hopDist;
        double hz = currentPos.z() + dirZ * hopDist;
        Double hy = findWalkableSurfaceAt(instance, (int) Math.floor(hx), currentPos.y(), (int) Math.floor(hz));
        if (hy != null && Math.abs(hy - currentPos.y()) <= 0.55) {
            clearNavigation();
            clearDoorPlay();
            inspectDoubleTakeTicks = 0;
            faceToward(threatPos);
            startParabolicHop(instance, new Pos(hx, hy, hz), State.IDLE, arcHeight);
            return true;
        }
        // Fallback: tiny in-place startled hop facing threat
        clearNavigation();
        clearDoorPlay();
        inspectDoubleTakeTicks = 0;
        faceToward(threatPos);
        startParabolicHop(instance, currentPos, State.IDLE, Math.min(0.28, arcHeight));
        return true;
    }

    /**
     * Updates Rem's sleepiness/day-night energy cycle, AFK motion tracking, sprint startles,
     * grudge glares, held-item curiosity, and smooth attentive player tracking.
     */
    private void tickExpressiveAwareness(InstanceContainer instance, ThreadLocalRandom rng) {
        long now = System.currentTimeMillis();

        // 1. Sleepiness & day/night energy rhythm (once per second)
        if (++moodUpdateTick >= 20) {
            moodUpdateTick = 0;
            if (bestFriendUuid != null && now >= bestFriendUntilMs) {
                bestFriendUuid = null;
                bestFriendName = null;
                bestFriendUntilMs = 0L;
            }
            if (state == State.SLEEP || state == State.NAP) {
                sleepiness = Math.max(0.0f, sleepiness - 3.2f);
                if (sleepiness <= 6.0f && stateTicksLeft > 30) {
                    stateTicksLeft = 30;
                }
            } else {
                float gain = isNight(instance) ? 1.15f : 0.55f;
                sleepiness = Math.min(100.0f, sleepiness + gain);
            }
        }

        // 2. Social scan every 10 ticks (0.5s): AFK tracking, sprint startle, grudge glare, held-item curiosity
        if (++socialScanTick >= 10) {
            socialScanTick = 0;
            boolean canInterrupt = (state == State.IDLE || state == State.IDLE_LONG || state == State.WALK);

            for (Player p : instance.getPlayers()) {
                if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR) {
                    continue;
                }
                Pos pp = p.getPosition();
                PlayerMemory mem = playerMemories.computeIfAbsent(p.getUuid(), k -> new PlayerMemory());
                if (mem.lastSeenPos == null || mem.lastSeenPos.distanceSquared(pp) > 0.04) {
                    mem.lastSeenPos = pp;
                    mem.lastMovedMs = now;
                }

                if (!canInterrupt || hopTicksLeft > 0 || state == State.HEAVY_MELEE) {
                    continue;
                }
                double dx = pp.x() - currentPos.x();
                double dz = pp.z() - currentPos.z();
                double distSq = dx * dx + dz * dz;
                double dy = Math.abs(pp.y() - currentPos.y());
                if (dy > 2.2) {
                    continue;
                }

                // 2a. Sprint Startle: player sprinting straight at Rem within 2.9 blocks!
                if (p.isSprinting() && distSq <= 2.9 * 2.9 && distSq > 0.25 && (now - lastStartleMs) >= 9_000L) {
                    double lookRad = Math.toRadians(pp.yaw());
                    double lookX = -Math.sin(lookRad);
                    double lookZ = Math.cos(lookRad);
                    double dist = Math.sqrt(distSq);
                    double towardRemDot = (lookX * (-dx / dist)) + (lookZ * (-dz / dist));
                    if (towardRemDot > 0.62) {
                        lastStartleMs = now;
                        tryStartleHopAway(instance, pp, 0.85, 0.30);
                        playRemStartleSfx(instance, rng);
                        showRandomQuip(STARTLE_QUIPS, 50, rng);
                        canInterrupt = false;
                        continue;
                    }
                }

                // 2b. Playful Grudge Glare: glaring warily at someone who recently punched Rem!
                if (mem.grudgeUntilMs > now && distSq <= 5.5 * 5.5) {
                    if (p.isSprinting() && distSq <= 3.8 * 3.8 && (now - lastStartleMs) >= 4_500L) {
                        lastStartleMs = now;
                        tryStartleHopAway(instance, pp, 0.90, 0.30);
                        playRemGrudgeHuffSfx(instance, rng);
                        showRandomQuip(GRUDGE_QUIPS, 55, rng);
                        canInterrupt = false;
                        continue;
                    }
                    if ((now - mem.lastGrudgeGlareMs) >= 8_000L && (state == State.IDLE || state == State.IDLE_LONG)) {
                        mem.lastGrudgeGlareMs = now;
                        faceToward(pp);
                        playRemGrudgeHuffSfx(instance, rng);
                        showRandomQuip(GRUDGE_QUIPS, 55, rng);
                        instance.sendGroupedPacket(new ParticlePacket(
                                Particle.ANGRY_VILLAGER,
                                false, false,
                                currentPos.x(), currentPos.y() + 1.45 * config.scale, currentPos.z(),
                                0.22f, 0.16f, 0.22f,
                                0.02f, 2
                        ));
                        canInterrupt = false;
                        continue;
                    }
                }

                // 2c. Held-Item Reactions (sweets/food, pillows/wool/feathers, weapons)
                if (distSq <= 4.8 * 4.8 && (now - mem.lastItemReactMs) >= 14_000L) {
                    ItemStack held = p.getItemInMainHand();
                    if (!held.isAir()) {
                        HeldItemReaction reaction = classifyHeldItem(held.material().key().value());
                        if (reaction == HeldItemReaction.WEAPON) {
                            mem.lastItemReactMs = now;
                            tryStartleHopAway(instance, pp, 0.65, 0.26);
                            playRemStartleSfx(instance, rng);
                            showRandomQuip(WEAPON_ITEM_QUIPS, 60, rng);
                            canInterrupt = false;
                        } else if (reaction == HeldItemReaction.FOOD && mem.grudgeUntilMs <= now) {
                            mem.lastItemReactMs = now;
                            faceToward(pp);
                            playRemInspectSfx(instance, rng);
                            showRandomQuip(FOOD_ITEM_QUIPS, 60, rng);
                            instance.sendGroupedPacket(new ParticlePacket(
                                    Particle.HAPPY_VILLAGER,
                                    false, false,
                                    currentPos.x(), currentPos.y() + 1.25 * config.scale, currentPos.z(),
                                    0.26f, 0.22f, 0.26f,
                                    0.02f, 4
                            ));
                            canInterrupt = false;
                        } else if (reaction == HeldItemReaction.PILLOW && mem.grudgeUntilMs <= now) {
                            mem.lastItemReactMs = now;
                            faceToward(pp);
                            if (state == State.IDLE || state == State.IDLE_LONG) {
                                clearNavigation();
                                inspectDoubleTakeTicks = 0;
                                transitionTo(State.BOOP, 20);
                            }
                            playRemBoopSfx(instance, rng);
                            showRandomQuip(PILLOW_ITEM_QUIPS, 60, rng);
                            spawnHeartParticles(instance);
                            canInterrupt = false;
                        }
                    }
                }
            }

            // If our Best Friend wandered a bit away while we're idling awake, eagerly cut idle short to tag along!
            if ((state == State.IDLE || state == State.IDLE_LONG)
                    && bestFriendUuid != null && now < bestFriendUntilMs
                    && sleepiness < 78.0f && stateTicksLeft > 14 && inspectDoubleTakeTicks <= 0) {
                Player friend = findPlayerByUuid(instance, bestFriendUuid);
                if (friend != null && friend.isOnline() && friend.getGameMode() != GameMode.SPECTATOR) {
                    double fDistSq = friend.getPosition().distanceSquared(currentPos);
                    if (fDistSq >= 4.2 * 4.2 && fDistSq <= 16.0 * 16.0) {
                        stateTicksLeft = 10;
                    }
                }
            }
        }

        // 3. Curious double-take after arriving at a landmark (crisp glance right -> left -> center, no slow spin!)
        if ((state == State.IDLE || state == State.IDLE_LONG) && inspectDoubleTakeTicks > 0) {
            inspectDoubleTakeTicks--;
            if (inspectDoubleTakeTicks == 36) {
                currentYawDeg = inspectBaseYawDeg + 26.0f;
            } else if (inspectDoubleTakeTicks == 22) {
                currentYawDeg = inspectBaseYawDeg - 26.0f;
                if (hasNearbyListener(instance, 14.0)) {
                    emitSound(instance, SoundEvent.ENTITY_FOX_SNIFF, 0.36f, 1.52f, 0.9);
                }
            } else if (inspectDoubleTakeTicks == 8) {
                currentYawDeg = inspectBaseYawDeg;
                if (hasNearbyListener(instance, 14.0)) {
                    emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.28f, 1.68f, 1.0);
                }
            }
            return;
        }

        // 4. Snappy attentive glance toward the most interesting nearby player while idle (avoids slow turntable spin!)
        if ((state == State.IDLE || state == State.IDLE_LONG) && (++attentiveTrackTick % 12) == 0) {
            Player focus = pickAttentiveFocusPlayer(instance, now);
            if (focus != null) {
                double dx = focus.getPosition().x() - currentPos.x();
                double dz = focus.getPosition().z() - currentPos.z();
                if (dx * dx + dz * dz > 0.16) {
                    float targetYaw = (float) Math.toDegrees(Math.atan2(dx, dz));
                    if (Math.abs(wrapAngleDiff(currentYawDeg, targetYaw)) >= 32.0f) {
                        currentYawDeg = targetYaw;
                    }
                }
                if ((now - lastIdleMuseMs) > 22_000L && rng.nextInt(28) == 0) {
                    lastIdleMuseMs = now;
                    showRandomQuip(isGrudgeAgainst(focus.getUuid(), now) ? GRUDGE_QUIPS : IDLE_MUSE_QUIPS, 65, rng);
                    playRemTalkChirp(instance, rng);
                }
            }
        }
    }

    /** Picks the highest-priority player within 7.5 blocks for Rem's attentive gaze. */
    private @Nullable Player pickAttentiveFocusPlayer(InstanceContainer instance, long now) {
        Player best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Player p : instance.getPlayers()) {
            if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR) {
                continue;
            }
            double distSq = p.getPosition().distanceSquared(currentPos);
            if (distSq > 7.5 * 7.5) {
                continue;
            }
            double score = 10.0 - Math.sqrt(distSq);
            if (isGrudgeAgainst(p.getUuid(), now)) {
                score += 6.0;
            } else if (p.getUuid().equals(bestFriendUuid) && now < bestFriendUntilMs) {
                score += 4.5;
            }
            ItemStack held = p.getItemInMainHand();
            if (!held.isAir() && classifyHeldItem(held.material().key().value()) != HeldItemReaction.NONE) {
                score += 5.0;
            }
            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    /** Finds a nearby grounded player who has been standing still long enough to be Rem's AFK nap buddy. */
    private @Nullable Player findAfkNapBuddy(InstanceContainer instance, long now) {
        Player best = null;
        double bestDistSq = 16.0 * 16.0;
        for (Player p : instance.getPlayers()) {
            if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR || p.isFlying()) {
                continue;
            }
            if (isGrudgeAgainst(p.getUuid(), now)) {
                continue;
            }
            PlayerMemory mem = playerMemories.get(p.getUuid());
            if (mem == null || mem.lastMovedMs <= 0L) {
                continue;
            }
            boolean isFriend = p.getUuid().equals(bestFriendUuid) && now < bestFriendUntilMs;
            long stillMs = now - mem.lastMovedMs;
            long thresholdMs = isFriend ? 18_000L : 26_000L;
            if (stillMs < thresholdMs) {
                continue;
            }
            double d2 = p.getPosition().distanceSquared(currentPos);
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                best = p;
            }
        }
        return best;
    }

    private void tick() {
        if (model == null || rig == null) {
            return;
        }
        rig.advanceTelemetryTick();
        rig.tickSpeech(config);

        InstanceContainer instance = instanceSupplier.get();
        if (instance == null || !config.enabled) {
            rig.despawnAll();
            return;
        }

        if (!warmSpotsScanned) {
            scanWarmSpots(instance);
        }

        State preState = resolveEffectiveState();
        ImpostorWorldView worldView = wrapWorld(instance);
        rig.syncViewers(
                worldView,
                currentPos.x(),
                currentPos.y(),
                currentPos.z(),
                config,
                preState.clipName(),
                animTimeSeconds,
                (float) Math.toRadians(currentYawDeg),
                toCadence(preState)
        );
        if (!rig.hasViewers()) {
            return;
        }

        if (hitboxEntity == null || hitboxEntity.isRemoved() || hitboxEntity.getInstance() != instance) {
            syncHitboxInstance(instance);
        }

        tickAi(instance);
        tickHumming(instance);
        tickPlayerCollisions(instance);
        tickScheduledSounds(instance);

        if (config.snowSlideParticles) {
            tickCleanParticles(instance);
        }

        animTimeSeconds += 0.05f;
        if (animTimeSeconds > 3600.0f) {
            animTimeSeconds %= 60.0f;
        }

        State effectiveState = resolveEffectiveState();
        float yawRad = (float) Math.toRadians(currentYawDeg);
        rig.updateActiveTiers(worldView, effectiveState.clipName(), animTimeSeconds, yawRad,
                toCadence(effectiveState), config, false);
    }

    /**
     * Drives Rem's live 3D humming/whistling listener sync, clean interruption on sleep/combat,
     * and cozy spontaneous whistling when awake around players in the lobby.
     */
    private void tickHumming(InstanceContainer instance) {
        if (!config.soundsEnabled || !config.enabled) {
            if (hummingManager.isPlaying()) {
                hummingManager.stop();
            }
            return;
        }
        if (hummingManager.isPlaying()) {
            if (state == State.HEAVY_MELEE || state == State.SLEEP || state == State.NAP) {
                hummingManager.stop();
                return;
            }
            if (++humSyncTick >= 10) {
                humSyncTick = 0;
                hummingManager.syncListeners(instance, currentPos);
            }
            return;
        }
        if (!"auto".equals(config.forcedAnimation) || hummingManager.getSongCount() == 0) {
            return;
        }
        boolean contentAwake = (state == State.IDLE || state == State.IDLE_LONG
                || state == State.WALK || state == State.SLIDE)
                && getMood() != Mood.GRUMPY;
        if (!contentAwake) {
            return;
        }
        if (--nextSpontaneousHumTicksLeft <= 0) {
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            if (hasNearbyListener(instance, 18.0)) {
                MinestomPetHummingManager.HumSong started = hummingManager.playSong(
                        null,
                        instance,
                        instanceSupplier::get,
                        this::getMouthPos,
                        getMood() == Mood.DROWSY
                );
                if (started != null && rng.nextDouble() < 0.45) {
                    showRandomQuip(HUM_QUIPS, 60, rng);
                }
                nextSpontaneousHumTicksLeft = rng.nextInt(1100, 1900); // ~55..95s between tunes
            } else {
                nextSpontaneousHumTicksLeft = rng.nextInt(200, 400);
            }
        }
    }

    private void tickAi(InstanceContainer instance) {
        if (!"auto".equals(config.forcedAnimation)) {
            state = resolveEffectiveState();
            ImpostorModelData.Clip forcedClip = model != null ? model.clip(state.clipName()) : null;
            if (forcedClip != null && !forcedClip.looping() && animTimeSeconds >= forcedClip.durationSeconds() + 0.35f) {
                animTimeSeconds = 0.0f;
            }
            return;
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();

        // Active Deadlock Heavy Melee windup -> dash -> slam sequence
        if (state == State.HEAVY_MELEE) {
            tickHeavyMelee(instance, rng);
            return;
        }

        // Update mood/sleepiness cycle, social awareness, item curiosity & attentive tracking
        tickExpressiveAwareness(instance, rng);

        // Politely close doors Rem walked through & run playful door-fidgeting when active
        tickDoorMaintenance(instance, rng);
        if (activePlayDoor != null && doorPlayTogglesLeft > 0) {
            tickDoorPlay(instance, rng);
        }

        // Active parabolic hop overrides ground stepping until landing
        if (hopTicksLeft > 0) {
            stepParabolicHop(instance);
            return;
        }

        // One-shot reactions (EMOTE / BOOP) return cleanly to Idle
        if (state == State.EMOTE || state == State.BOOP) {
            if (--stateTicksLeft <= 0) {
                transitionTo(rng.nextDouble() < 0.45 ? State.IDLE_LONG : State.IDLE, rng.nextInt(50, 120));
            }
            return;
        }

        // Active multi-waypoint walking / snow sliding
        if ((state == State.WALK || state == State.SLIDE) && !waypoints.isEmpty()) {
            tickFollowWaypoints(instance, rng);
            return;
        }

        // Cozy ambient emerald-candle crackle while idling or resting near players
        if ((state == State.IDLE || state == State.IDLE_LONG || state == State.SLEEP || state == State.NAP)
                && --candleAmbientTicksLeft <= 0) {
            candleAmbientTicksLeft = rng.nextInt(140, 260);
            if (hasNearbyListener(instance, 12.0)) {
                playRemCandleAmbientSfx(instance, rng);
            }
        }

        // Cozy snoring/purring + dreamy Deadlock sleep-talking while resting
        if (state == State.SLEEP || state == State.NAP) {
            if (--sleepSnoreTicksLeft <= 0) {
                sleepSnoreTicksLeft = rng.nextInt(130, 230);
                if (hasNearbyListener(instance, 16.0)) {
                    playRemSnoreOrPurrSfx(instance, rng);
                }
            }
            if (rng.nextInt(210) == 0) {
                showRandomQuip(SLEEP_TALK_QUIPS, 60, rng);
            }
        }

        if (--stateTicksLeft <= 0) {
            chooseNextAdventure(instance, rng);
        }
    }

    /**
     * High-level exploration brain: actively navigates to warm firesides/lanterns when sleepy,
     * explores unvisited lobby sectors around obstacles &amp; up stairs, slides across snow,
     * inspects landmarks, and visits players.
     */
    private void chooseNextAdventure(InstanceContainer instance, ThreadLocalRandom rng) {
        clearNavigation();
        inspectDoubleTakeTicks = 0;
        long now = System.currentTimeMillis();
        Mood mood = getMood();

        // 0. Best Friend Tag-Along: happily follow behind Rem's current favorite friend!
        if (config.visitPlayers && mood != Mood.GRUMPY && sleepiness < 78.0f
                && bestFriendUuid != null && now < bestFriendUntilMs) {
            Player friend = findPlayerByUuid(instance, bestFriendUuid);
            if (friend != null && friend.isOnline() && friend.getGameMode() != GameMode.SPECTATOR && !friend.isFlying()) {
                double distSq = friend.getPosition().distanceSquared(currentPos);
                if (distSq >= 3.2 * 3.2 && distSq <= 16.0 * 16.0) {
                    Pos dest = snapToFloor(instance, friend.getPosition());
                    List<Pos> path = findPathAStar(instance, currentPos, dest, 2.2);
                    if (path != null && !path.isEmpty()) {
                        visitPlayerUuid = friend.getUuid();
                        startJourney(path, ArrivalAction.TAG_ALONG, false);
                        return;
                    }
                }
            }
        }

        // 1. Sleepy time -> seek out an AFK nap buddy's shoes or a real warm fireside/lantern!
        boolean wantRest = (exploreLegsBeforeRest <= 0) || (sleepiness >= 82.0f);
        if (wantRest) {
            exploreLegsBeforeRest = rng.nextInt(3, 6);
            Player afkBuddy = findAfkNapBuddy(instance, now);
            if (afkBuddy != null && rng.nextDouble() < 0.65) {
                Pos buddyFloor = snapToFloor(instance, afkBuddy.getPosition());
                Pos standNear = findStandableAdjacent(instance, buddyFloor.blockX(), buddyFloor.blockY(), buddyFloor.blockZ());
                if (standNear != null) {
                    if (standNear.distanceSquared(currentPos) <= 2.25) {
                        startAfkBuddyNap(instance, afkBuddy, rng);
                        return;
                    }
                    List<Pos> path = findPathAStar(instance, currentPos, standNear, 1.35);
                    if (path != null && !path.isEmpty()) {
                        afkNapTargetUuid = afkBuddy.getUuid();
                        startJourney(path, ArrivalAction.AFK_NAP_BUDDY, false);
                        return;
                    }
                }
            }
            if (config.cozySpotSeeking && !warmSpots.isEmpty()) {
                WarmSpot chosen = pickWarmNapSpot(instance, rng);
                if (chosen != null) {
                    if (chosen.standPos.distanceSquared(currentPos) <= 2.25) {
                        startRestingAtWarmSpot(instance, chosen, rng);
                        return;
                    }
                    List<Pos> path = findPathAStar(instance, currentPos, chosen.standPos, 1.35);
                    if (path != null && !path.isEmpty()) {
                        targetWarmSpot = chosen;
                        startJourney(path, ArrivalAction.WARM_NAP, false);
                        return;
                    }
                }
            }
            startRestingGeneric(instance, rng);
            return;
        }

        double roll = rng.nextDouble();

        // 2. Social curiosity: walk over to greet a player chilling in the lobby
        if (config.visitPlayers && mood != Mood.GRUMPY && roll < 0.24 && (now - lastPlayerVisitMs) > 22_000L) {
            Player candidate = findSocialVisitPlayer(instance, rng);
            if (candidate != null && !isGrudgeAgainst(candidate.getUuid(), now)) {
                Pos dest = snapToFloor(instance, candidate.getPosition());
                List<Pos> path = findPathAStar(instance, currentPos, dest, 2.5);
                if (path != null && path.size() >= 2) {
                    lastPlayerVisitMs = now;
                    visitPlayerUuid = candidate.getUuid();
                    exploreLegsBeforeRest--;
                    startJourney(path, ArrivalAction.GREET_PLAYER, false);
                    return;
                }
            }
        }

        // 3. Dedicated downhill/flat snow slide run when on snow/ice (extra lively during daytime / playful mood!)
        double slideThreshold = (!isNight(instance) && mood == Mood.PLAYFUL) ? 0.54 : 0.44;
        if (roll < slideThreshold && mood != Mood.DROWSY && isSnowyOrIcy(instance, currentPos)) {
            List<Pos> slidePath = pickSnowSlideRun(instance, currentPos, rng);
            if (slidePath != null && !slidePath.isEmpty()) {
                exploreLegsBeforeRest--;
                startJourney(slidePath, ArrivalAction.NONE, true);
                playRemSlideStartSfx(instance, rng);
                maybeShowSlideQuip(rng);
                return;
            }
        }

        // 3b. Playful door-fidgeting: visit a player-interactable door and play peek-a-boo with it!
        if (!interactableDoors.isEmpty()
                && (mood == Mood.PLAYFUL || mood == Mood.CURIOUS)
                && (now - lastDoorPlayMs) > 35_000L
                && roll < 0.62) {
            InteractableDoor door = pickNearbyPlayDoor(rng);
            if (door != null) {
                if (door.standPos.distanceSquared(currentPos) <= 2.25) {
                    startDoorPlay(instance, door, rng);
                    return;
                }
                List<Pos> path = findPathAStar(instance, currentPos, door.standPos, 1.35);
                if (path != null && !path.isEmpty()) {
                    targetPlayDoor = door;
                    exploreLegsBeforeRest--;
                    startJourney(path, ArrivalAction.PLAY_DOOR, false);
                    return;
                }
            }
        }

        // 4. Landmark curiosity: visit a sign, jukebox, flower, campfire, or lantern
        if (roll < 0.72) {
            Pos poi = findNearbyInterestBlock(instance, rng);
            if (poi != null && poi.distanceSquared(currentPos) > 3.5) {
                Pos standNear = findStandableAdjacent(instance, poi.blockX(), poi.blockY(), poi.blockZ());
                if (standNear != null) {
                    List<Pos> path = findPathAStar(instance, currentPos, standNear, 1.4);
                    if (path != null && !path.isEmpty()) {
                        inspectLookTarget = poi;
                        exploreLegsBeforeRest--;
                        startJourney(path, ArrivalAction.INSPECT_POI, false);
                        return;
                    }
                }
            }
        }

        // 5. Broad lobby exploration via stair/slab-aware A* preferring unvisited 6x6 sectors
        if (config.exploreLobby && roll < 0.92) {
            List<Pos> explorePath = planLobbyExplorationPath(instance, rng);
            if (explorePath != null && !explorePath.isEmpty()) {
                exploreLegsBeforeRest--;
                startJourney(explorePath, ArrivalAction.NONE, false);
                return;
            }
        }

        // 6. Short relaxed idle / pillow-rest fidget before moving again
        State nextIdle = rng.nextDouble() < 0.50 ? State.IDLE_LONG : State.IDLE;
        transitionTo(nextIdle, rng.nextInt(45, 110));
    }

    private void startJourney(List<Pos> path, ArrivalAction onArrive, boolean forceSlide) {
        waypoints.clear();
        waypoints.addAll(path);
        arrivalAction = onArrive;
        stuckCheckPos = currentPos;
        stuckCheckTicks = 0;
        transitionTo(forceSlide ? State.SLIDE : State.WALK, Math.max(100, path.size() * 35 + 80));
    }

    private void tickFollowWaypoints(InstanceContainer instance, ThreadLocalRandom rng) {
        if (--stateTicksLeft <= 0 || waypoints.isEmpty()) {
            finishJourney(instance, rng, false);
            return;
        }

        // Anti-stuck progress check every 22 ticks
        if (++stuckCheckTicks >= 22) {
            double movedSq = (currentPos.x() - stuckCheckPos.x()) * (currentPos.x() - stuckCheckPos.x())
                    + (currentPos.z() - stuckCheckPos.z()) * (currentPos.z() - stuckCheckPos.z());
            stuckCheckPos = currentPos;
            stuckCheckTicks = 0;
            if (movedSq < 0.14) {
                clearNavigation();
                transitionTo(State.IDLE, 35);
                return;
            }
        }

        Pos target = waypoints.peekFirst();
        if (target == null) {
            finishJourney(instance, rng, true);
            return;
        }

        double dx = target.x() - currentPos.x();
        double dz = target.z() - currentPos.z();
        double distSq = dx * dx + dz * dz;
        if (distSq <= 0.18 * 0.18) {
            waypoints.pollFirst();
            markSectorVisited(currentPos);
            if (waypoints.isEmpty()) {
                finishJourney(instance, rng, true);
                return;
            }
            target = waypoints.peekFirst();
            dx = target.x() - currentPos.x();
            dz = target.z() - currentPos.z();
            distSq = dx * dx + dz * dz;
        }

        // Dynamic mid-path snow sliding across flat or downhill snowy stretches
        boolean onSnow = isSnowyOrIcy(instance, currentPos);
        boolean downhillOrFlat = (target.y() - currentPos.y()) <= 0.18;
        if (state == State.WALK && onSnow && downhillOrFlat && distSq >= 2.4 * 2.4 && rng.nextInt(28) == 0) {
            if (isSnowyOrIcy(instance, target)) {
                transitionTo(State.SLIDE, Math.max(stateTicksLeft, 45));
                playRemSlideStartSfx(instance, rng);
                maybeShowSlideQuip(rng);
            }
        } else if (state == State.SLIDE && (!onSnow || !downhillOrFlat)) {
            transitionTo(State.WALK, Math.max(stateTicksLeft, 60));
        }

        double dist = Math.sqrt(Math.max(distSq, 1e-6));
        boolean sliding = (state == State.SLIDE);
        Mood mood = getMood();

        // Mid-walk sleepy yawn pause when drowsy!
        if (!sliding && mood == Mood.DROWSY && rng.nextInt(150) == 0) {
            long now = System.currentTimeMillis();
            if ((now - lastDrowsyYawnMs) > 16_000L) {
                lastDrowsyYawnMs = now;
                clearNavigation();
                transitionTo(State.IDLE_LONG, 38);
                showRandomQuip(DROWSY_YAWN_QUIPS, 55, rng);
                if (hasNearbyListener(instance, 16.0)) {
                    playRemYawnSfx(instance, rng);
                }
                return;
            }
        }

        double moodSpeedMul = switch (mood) {
            case PLAYFUL -> 1.08;
            case DROWSY -> 0.74;
            case GRUMPY -> 1.05;
            case CURIOUS -> 1.00;
        };
        double speed = (sliding ? config.walkSpeed * 1.55 : config.walkSpeed) * moodSpeedMul;
        double stepDist = Math.min(dist, speed / 20.0);
        double dirX = dx / dist;
        double dirZ = dz / dist;

        double nextX = currentPos.x() + dirX * stepDist;
        double nextZ = currentPos.z() + dirZ * stepDist;

        // Open any closed player-permitted door right in front of Rem before stepping through!
        openDoorAlongStep(instance, nextX, nextZ, dirX, dirZ, rng);

        Double nextY = findWalkableSurfaceAt(instance, (int) Math.floor(nextX), currentPos.y(), (int) Math.floor(nextZ), regionManager);
        if (nextY == null) {
            // If the next waypoint itself is a valid close ledge/step, hop directly to it
            Double wpY = findWalkableSurfaceAt(instance, target.blockX(), currentPos.y(), target.blockZ(), regionManager);
            if (dist <= 1.5 && wpY != null) {
                startParabolicHop(instance, new Pos(target.x(), wpY, target.z()), State.WALK, 0.44);
                return;
            }
            finishJourney(instance, rng, false);
            return;
        }

        float targetYaw = (float) Math.toDegrees(Math.atan2(dirX, dirZ));
        currentYawDeg = approachAngle(currentYawDeg, targetYaw, sliding ? 18.0f : 32.0f);

        double dy = nextY - currentPos.y();
        // Smoothly glide up stairs/slabs (<= 0.55), launch crisp parabolic JUMP hop on full steps (> 0.55) or drops (< -0.55)!
        if (dy > 0.55 || dy < -0.55) {
            double hopDist = Math.min(dist, 0.72);
            double hx = currentPos.x() + dirX * hopDist;
            double hz = currentPos.z() + dirZ * hopDist;
            Double hy = findWalkableSurfaceAt(instance, (int) Math.floor(hx), currentPos.y(), (int) Math.floor(hz));
            Pos land = hy != null ? new Pos(hx, hy, hz) : new Pos(nextX, nextY, nextZ);
            startParabolicHop(instance, land, State.WALK, dy > 0 ? 0.42 : 0.25);
            return;
        }

        // Occasional spontaneous playful bunny-hop on open ground (more frequent when playful!)
        int hopChance = (mood == Mood.PLAYFUL) ? 115 : (mood == Mood.DROWSY ? 420 : 190);
        if (!sliding && dist > 1.5 && Math.abs(dy) < 0.2 && rng.nextInt(hopChance) == 0) {
            double hx = currentPos.x() + dirX * 0.80;
            double hz = currentPos.z() + dirZ * 0.80;
            Double hy = findWalkableSurfaceAt(instance, (int) Math.floor(hx), currentPos.y(), (int) Math.floor(hz));
            if (hy != null && Math.abs(hy - currentPos.y()) <= 0.55) {
                startParabolicHop(instance, new Pos(hx, hy, hz), State.WALK, 0.36);
                return;
            }
        }

        double smoothedY = Math.abs(dy) < 0.04 ? nextY : currentPos.y() + dy * 0.50;
        currentPos = new Pos(nextX, smoothedY, nextZ);
        syncMovementEntities(instance, sliding ? State.SLIDE : State.WALK, false);

        // Soft surface-aware pitter-patter footsteps & snow-glide swish
        if (sliding) {
            if (++slideLoopTick >= 6) {
                slideLoopTick = 0;
                if (hasNearbyListener(instance, 16.0)) {
                    playRemSlideLoopSfx(instance, rng);
                }
            }
        } else {
            if (++footstepTick >= 7) {
                footstepTick = 0;
                if (hasNearbyListener(instance, 14.0)) {
                    playRemFootstepSfx(instance, onSnow, rng);
                }
            }
        }
    }

    private void finishJourney(InstanceContainer instance, ThreadLocalRandom rng, boolean reachedGoal) {
        ArrivalAction action = arrivalAction;
        Pos lookTarget = inspectLookTarget;
        WarmSpot warm = targetWarmSpot;
        UUID greetUuid = visitPlayerUuid;
        UUID afkUuid = afkNapTargetUuid;
        InteractableDoor playDoor = targetPlayDoor;
        clearNavigation();
        syncMovementEntities(instance, State.IDLE, true);
        markSectorVisited(currentPos);

        if (reachedGoal) {
            switch (action) {
                case WARM_NAP -> {
                    if (warm != null) {
                        startRestingAtWarmSpot(instance, warm, rng);
                    } else {
                        startRestingGeneric(instance, rng);
                    }
                    return;
                }
                case PLAY_DOOR -> {
                    if (playDoor != null && playDoor.standPos.distanceSquared(currentPos) <= 4.0) {
                        startDoorPlay(instance, playDoor, rng);
                        return;
                    }
                }
                case INSPECT_POI -> {
                    if (lookTarget != null) {
                        faceToward(lookTarget);
                    }
                    this.inspectBaseYawDeg = this.currentYawDeg;
                    this.inspectDoubleTakeTicks = 38;
                    if (rng.nextDouble() < 0.70) {
                        showRandomQuip(INSPECT_QUIPS, 55, rng);
                    }
                    playRemInspectSfx(instance, rng);
                    transitionTo(rng.nextDouble() < 0.5 ? State.IDLE_LONG : State.IDLE, rng.nextInt(65, 115));
                    return;
                }
                case GREET_PLAYER -> {
                    Player p = greetUuid != null ? findPlayerByUuid(instance, greetUuid) : null;
                    if (p != null && p.isOnline() && p.getPosition().distanceSquared(currentPos) < 64.0) {
                        faceToward(p.getPosition());
                        showRandomQuip(GREET_QUIPS, 65, rng);
                        playRemGreetSfx(instance, rng);
                        transitionTo(rng.nextDouble() < 0.5 ? State.BOOP : State.EMOTE, 22);
                        return;
                    }
                }
                case TAG_ALONG -> {
                    Player p = greetUuid != null ? findPlayerByUuid(instance, greetUuid) : null;
                    if (p != null && p.isOnline() && p.getPosition().distanceSquared(currentPos) < 64.0) {
                        faceToward(p.getPosition());
                        long now = System.currentTimeMillis();
                        if ((now - lastFriendTagQuipMs) > 14_000L && rng.nextDouble() < 0.65) {
                            lastFriendTagQuipMs = now;
                            showRandomQuip(FRIEND_QUIPS, 60, rng);
                            playRemGreetSfx(instance, rng);
                        }
                        transitionTo(State.BOOP, 20);
                        return;
                    }
                }
                case AFK_NAP_BUDDY -> {
                    Player p = afkUuid != null ? findPlayerByUuid(instance, afkUuid) : null;
                    if (p != null && p.isOnline() && p.getPosition().distanceSquared(currentPos) < 16.0) {
                        startAfkBuddyNap(instance, p, rng);
                        return;
                    }
                }
                case NONE -> {
                }
            }
        }

        double r = rng.nextDouble();
        currentYawDeg = chooseTailSafeYaw(instance, currentPos, currentYawDeg);
        if (r < 0.50) {
            transitionTo(State.IDLE, rng.nextInt(35, 85));
        } else if (r < 0.85) {
            transitionTo(State.IDLE_LONG, rng.nextInt(55, 115));
        } else {
            startRestingGeneric(instance, rng);
        }
    }

    private void startAfkBuddyNap(InstanceContainer instance, Player buddy, ThreadLocalRandom rng) {
        faceToward(buddy.getPosition());
        currentYawDeg = chooseTailSafeYaw(instance, currentPos, currentYawDeg);
        transitionTo(State.SLEEP, rng.nextInt(160, 280));
        sleepSnoreTicksLeft = rng.nextInt(95, 165);
        showRandomQuip(AFK_NAP_QUIPS, 65, rng);
        playRemCurledSleepSfx(instance, rng);
    }

    private void startRestingAtWarmSpot(InstanceContainer instance, WarmSpot spot, ThreadLocalRandom rng) {
        lastNappedWarmSpot = spot;
        faceToward(spot.heatSourcePos);
        currentYawDeg = chooseTailSafeYaw(instance, currentPos, currentYawDeg);
        boolean openSky = hasBalloonHeadroom(instance, currentPos);
        // Indoors / under roofs or lantern beams -> always curl up peacefully in SLEEP so balloon never clips!
        // Outdoors -> alternate between curled-up SLEEP and giant floating pillow balloon NAP!
        State restState = (openSky && !spot.sheltered && rng.nextDouble() < 0.45) ? State.NAP : State.SLEEP;
        transitionTo(restState, rng.nextInt(160, 300));
        sleepSnoreTicksLeft = rng.nextInt(100, 170);
        if (restState == State.NAP) {
            showRandomQuip(BALLOON_NAP_QUIPS, 65, rng);
            playRemBalloonNapSfx(instance, rng);
        } else {
            showRandomQuip(FIRE_NAP_QUIPS, 65, rng);
            playRemCurledSleepSfx(instance, rng);
        }
    }

    private void startRestingGeneric(InstanceContainer instance, ThreadLocalRandom rng) {
        currentYawDeg = chooseTailSafeYaw(instance, currentPos, currentYawDeg);
        boolean openSky = hasBalloonHeadroom(instance, currentPos);
        double balloonChance = isNight(instance) ? 0.35 : 0.52;
        State restState = (openSky && rng.nextDouble() < balloonChance) ? State.NAP : State.SLEEP;
        transitionTo(restState, rng.nextInt(140, 260));
        sleepSnoreTicksLeft = rng.nextInt(100, 170);
        if (restState == State.NAP) {
            if (rng.nextDouble() < 0.70) {
                showRandomQuip(BALLOON_NAP_QUIPS, 60, rng);
            }
            playRemBalloonNapSfx(instance, rng);
        } else {
            if (rng.nextDouble() < 0.65) {
                showRandomQuip(FIRE_NAP_QUIPS, 60, rng);
            }
            playRemCurledSleepSfx(instance, rng);
        }
    }

    /**
     * Picks a yaw angle near {@code preferredYawDeg} where Rem's long ~1.5m tail behind him
     * points into open air rather than stabbing into a wall or raised block.
     */
    private static float chooseTailSafeYaw(InstanceContainer instance, Pos pos, float preferredYawDeg) {
        float bestYaw = preferredYawDeg;
        int bestScore = Integer.MIN_VALUE;
        int baseY = (int) Math.floor(pos.y() + 0.15);
        for (int k = 0; k < 8; k++) {
            float candYaw = preferredYawDeg + (k == 0 ? 0f : (k % 2 == 1 ? ((k + 1) / 2) * 45f : -(k / 2) * 45f));
            double rad = Math.toRadians(candYaw);
            // Tail extends backward along (-sin(yaw), -cos(yaw))
            double tx1 = pos.x() - Math.sin(rad) * 0.90;
            double tz1 = pos.z() - Math.cos(rad) * 0.90;
            double tx2 = pos.x() - Math.sin(rad) * 1.50;
            double tz2 = pos.z() - Math.cos(rad) * 1.50;
            int score = (k == 0) ? 3 : 0; // slight preference to keep facing toward fire/landmark if tail is clear
            if (isHeadPassable(instance.getBlock((int) Math.floor(tx1), baseY, (int) Math.floor(tz1)))) {
                score += 6;
            }
            if (isHeadPassable(instance.getBlock((int) Math.floor(tx2), baseY, (int) Math.floor(tz2)))) {
                score += 4;
            }
            if (score > bestScore) {
                bestScore = score;
                bestYaw = candYaw;
            }
        }
        return bestYaw;
    }

    private void startParabolicHop(InstanceContainer instance, Pos endPos, State resumeState, double arcHeight) {
        this.hopStartPos = this.currentPos;
        this.hopEndPos = endPos;
        this.hopArcHeight = arcHeight;
        this.hopResumeState = resumeState;
        this.hopTicksTotal = endPos.y() >= currentPos.y() ? 8 : 6;
        this.hopTicksLeft = this.hopTicksTotal;
        transitionTo(State.JUMP, this.hopTicksTotal);
        if (hasNearbyListener(instance, 16.0)) {
            playRemJumpSfx(instance, ThreadLocalRandom.current());
        }
    }

    private void stepParabolicHop(InstanceContainer instance) {
        hopTicksLeft--;
        double t = 1.0 - (hopTicksLeft / (double) Math.max(1, hopTicksTotal));
        double x = hopStartPos.x() + (hopEndPos.x() - hopStartPos.x()) * t;
        double z = hopStartPos.z() + (hopEndPos.z() - hopStartPos.z()) * t;
        double baseY = hopStartPos.y() + (hopEndPos.y() - hopStartPos.y()) * t;
        double arc = hopArcHeight * 4.0 * t * (1.0 - t);
        currentPos = new Pos(x, baseY + arc, z);
        syncMovementEntities(instance, State.JUMP, true);

        if (hopTicksLeft <= 0) {
            currentPos = hopEndPos;
            syncMovementEntities(instance, hopResumeState, true);
            transitionTo(hopResumeState, Math.max(30, stateTicksLeft));
            if (hasNearbyListener(instance, 16.0)) {
                playRemLandSfx(instance, isSnowyOrIcy(instance, currentPos), ThreadLocalRandom.current());
            }
        }
    }

    private void clearHop() {
        hopTicksLeft = 0;
        hopTicksTotal = 0;
    }

    private void clearHeavyMelee() {
        heavyMeleeTick = 0;
        heavyMeleeTargetUuid = null;
        heavyMeleeHitAnyone = false;
    }

    private void clearNavigation() {
        waypoints.clear();
        arrivalAction = ArrivalAction.NONE;
        inspectLookTarget = null;
        targetWarmSpot = null;
        visitPlayerUuid = null;
        afkNapTargetUuid = null;
        targetPlayDoor = null;
    }

    private void clearDoorPlay() {
        activePlayDoor = null;
        doorPlayTogglesLeft = 0;
        doorPlayNextToggleTicks = 0;
    }

    /** Opens a closed player-permitted door immediately ahead along Rem's walking step. */
    private void openDoorAlongStep(
            InstanceContainer instance, double nextX, double nextZ, double dirX, double dirZ, ThreadLocalRandom rng
    ) {
        if (regionManager == null) {
            return;
        }
        int baseY = (int) Math.floor(currentPos.y() + 0.15);
        int[][] probes = {
                {(int) Math.floor(nextX), (int) Math.floor(nextZ)},
                {(int) Math.floor(currentPos.x() + dirX * 0.78), (int) Math.floor(currentPos.z() + dirZ * 0.78)}
        };
        for (int[] p : probes) {
            int bx = p[0];
            int bz = p[1];
            if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) continue;
            for (int dy = 0; dy <= 1; dy++) {
                int by = baseY + dy;
                Block b = instance.getBlock(bx, by, bz);
                if (canRemInteractWithDoor(b, bx, by, bz) && !"true".equals(b.getProperty("open"))) {
                    if (setDoorOpen(instance, bx, by, bz, true)) {
                        int lowerY = "upper".equals(b.getProperty("half")) ? by - 1 : by;
                        recentlyOpenedDoorPos = new Pos(bx + 0.5, lowerY, bz + 0.5);
                        doorCloseTimerTicks = 26;
                        shouldCloseOpenedDoor = rng.nextDouble() < 0.78;
                        return;
                    }
                }
            }
        }
    }

    /** Politely closes a door Rem walked through once he's cleanly past and no player is inside the doorway. */
    private void tickDoorMaintenance(InstanceContainer instance, ThreadLocalRandom rng) {
        if (recentlyOpenedDoorPos == null) {
            return;
        }
        if (--doorCloseTimerTicks > 0) {
            return;
        }
        if (!shouldCloseOpenedDoor) {
            recentlyOpenedDoorPos = null;
            return;
        }
        double remDistSq = currentPos.distanceSquared(recentlyOpenedDoorPos);
        if (remDistSq < 1.35 * 1.35) {
            // Still inside the doorway; re-check shortly
            doorCloseTimerTicks = 10;
            return;
        }
        // Leave door politely open if a player (e.g. best friend tagging along) is right inside/behind it
        for (Player p : instance.getPlayers()) {
            if (p.isOnline() && p.getGameMode() != GameMode.SPECTATOR
                    && p.getPosition().distanceSquared(recentlyOpenedDoorPos) < 1.35 * 1.35) {
                recentlyOpenedDoorPos = null;
                return;
            }
        }
        setDoorOpen(instance, recentlyOpenedDoorPos.blockX(), recentlyOpenedDoorPos.blockY(), recentlyOpenedDoorPos.blockZ(), false);
        recentlyOpenedDoorPos = null;
    }

    private @Nullable InteractableDoor pickNearbyPlayDoor(ThreadLocalRandom rng) {
        List<InteractableDoor> nearby = new ArrayList<>();
        for (InteractableDoor d : interactableDoors) {
            if (d.standPos.distanceSquared(currentPos) <= 24.0 * 24.0) {
                nearby.add(d);
            }
        }
        if (nearby.isEmpty()) {
            return null;
        }
        return nearby.get(rng.nextInt(nearby.size()));
    }

    private void startDoorPlay(InstanceContainer instance, InteractableDoor door, ThreadLocalRandom rng) {
        Block b = instance.getBlock(door.doorPos.blockX(), door.doorPos.blockY(), door.doorPos.blockZ());
        if (!canRemInteractWithDoor(b, door.doorPos.blockX(), door.doorPos.blockY(), door.doorPos.blockZ())) {
            transitionTo(State.IDLE, rng.nextInt(40, 75));
            return;
        }
        lastDoorPlayMs = System.currentTimeMillis();
        activePlayDoor = door;
        doorPlayOriginalOpen = "true".equals(b.getProperty("open"));
        doorPlayTogglesLeft = rng.nextInt(3, 5); // 3..4 playful creak/click toggles!
        doorPlayNextToggleTicks = 8;
        doorPlayUsePaired = false;
        inspectDoubleTakeTicks = 0;
        faceToward(door.doorPos);
        showRandomQuip(DOOR_PLAY_QUIPS, 65, rng);
        playRemTalkChirp(instance, rng);
        transitionTo(State.IDLE, Math.max(80, doorPlayTogglesLeft * 20 + 18));
    }

    /** Plays peek-a-boo / fidgets playfully with a player-permitted door, restoring its state on the final click. */
    private void tickDoorPlay(InstanceContainer instance, ThreadLocalRandom rng) {
        if (activePlayDoor == null || doorPlayTogglesLeft <= 0) {
            clearDoorPlay();
            return;
        }
        if (state != State.IDLE && state != State.IDLE_LONG && state != State.BOOP) {
            clearDoorPlay();
            return;
        }
        if (currentPos.distanceSquared(activePlayDoor.doorPos) > 3.2 * 3.2) {
            clearDoorPlay();
            return;
        }
        // Politely stop fidgeting if a player walks right into the doorway
        for (Player p : instance.getPlayers()) {
            if (p.isOnline() && p.getGameMode() != GameMode.SPECTATOR
                    && p.getPosition().distanceSquared(activePlayDoor.doorPos) < 1.25 * 1.25) {
                clearDoorPlay();
                return;
            }
        }

        faceToward(activePlayDoor.doorPos);
        if (--doorPlayNextToggleTicks > 0) {
            return;
        }

        boolean isFinal = (doorPlayTogglesLeft == 1);
        if (isFinal) {
            // Put the door (and paired double-door leaf if present) neatly back how Rem found it!
            setDoorOpen(instance, activePlayDoor.doorPos.blockX(), activePlayDoor.doorPos.blockY(), activePlayDoor.doorPos.blockZ(), doorPlayOriginalOpen);
            if (activePlayDoor.pairedDoorPos != null) {
                setDoorOpen(instance, activePlayDoor.pairedDoorPos.blockX(), activePlayDoor.pairedDoorPos.blockY(), activePlayDoor.pairedDoorPos.blockZ(), doorPlayOriginalOpen);
            }
            if (hasNearbyListener(instance, 14.0)) {
                playRemTalkChirp(instance, rng);
            }
            clearDoorPlay();
            return;
        }

        Pos chosen = (doorPlayUsePaired && activePlayDoor.pairedDoorPos != null)
                ? activePlayDoor.pairedDoorPos
                : activePlayDoor.doorPos;
        if (activePlayDoor.pairedDoorPos != null) {
            doorPlayUsePaired = !doorPlayUsePaired;
        }
        toggleDoor(instance, chosen.blockX(), chosen.blockY(), chosen.blockZ());

        // Expressive reaction on middle toggles: occasional happy BOOP smile or excited mini-hop!
        if (doorPlayTogglesLeft == 3 && rng.nextDouble() < 0.55) {
            transitionTo(State.BOOP, 16);
        } else if (doorPlayTogglesLeft == 2 && rng.nextDouble() < 0.45 && hopTicksLeft <= 0) {
            startParabolicHop(instance, currentPos, State.IDLE, 0.30);
        }
        doorPlayTogglesLeft--;
        doorPlayNextToggleTicks = rng.nextInt(14, 20);
    }

    private void syncMovementEntities(InstanceContainer instance, State moveState, boolean forceAll) {
        if (rig != null) {
            rig.sendAnchorMove(currentPos.x(), currentPos.y(), currentPos.z(), toCadence(moveState), config, forceAll);
        }
        if ((forceAll || (++hitboxSyncTick % Math.max(1, config.updateIntervalTicks)) == 0)
                && hitboxEntity != null && hitboxEntity.getInstance() == instance) {
            hitboxEntity.teleport(currentPos);
        }
    }

    private @Nullable ImpostorWorldView wrapWorld(@Nullable InstanceContainer instance) {
        if (instance == null) {
            return null;
        }
        if (core != null) {
            return core.getImpostorApi().wrapInstance(instance);
        }
        if (cachedWrappedInstance != instance || cachedWorldView == null) {
            cachedWrappedInstance = instance;
            cachedWorldView = new MinestomImpostorWorldView(instance);
        }
        return cachedWorldView;
    }

    private static ImpostorAnimationCadence toCadence(State state) {
        return switch (state) {
            case SLEEP, NAP -> ImpostorAnimationCadence.SLEEP;
            case IDLE, IDLE_LONG -> ImpostorAnimationCadence.IDLE;
            default -> ImpostorAnimationCadence.FAST;
        };
    }

    private void transitionTo(State next, int durationTicks) {
        if (this.state != next) {
            this.state = next;
            this.animTimeSeconds = 0.0f;
        }
        this.stateTicksLeft = durationTicks;
    }

    private State resolveEffectiveState() {
        return switch (config.forcedAnimation) {
            case "idle" -> State.IDLE;
            case "idle_long" -> State.IDLE_LONG;
            case "walk" -> State.WALK;
            case "sleep" -> State.SLEEP;
            case "nap" -> State.NAP;
            case "emote" -> State.EMOTE;
            case "heavy_melee" -> State.HEAVY_MELEE;
            case "slide" -> State.SLIDE;
            case "jump" -> State.JUMP;
            case "boop" -> State.BOOP;
            default -> state;
        };
    }

    private void faceToward(Pos target) {
        double dx = target.x() - currentPos.x();
        double dz = target.z() - currentPos.z();
        if (dx * dx + dz * dz > 1e-4) {
            currentYawDeg = (float) Math.toDegrees(Math.atan2(dx, dz));
        }
    }

    private void maybeShowSlideQuip(ThreadLocalRandom rng) {
        long now = System.currentTimeMillis();
        if ((now - lastSlideQuipMs) > 10_000L && rng.nextDouble() < 0.65) {
            lastSlideQuipMs = now;
            showRandomQuip(SLIDE_QUIPS, 52, rng);
        }
    }

    private void showRandomQuip(String[] pool, int durationTicks, ThreadLocalRandom rng) {
        String chosen = pool[rng.nextInt(pool.length)];
        if (pool.length > 1 && chosen.equals(lastSpokenQuip)) {
            chosen = pool[(rng.nextInt(pool.length - 1) + 1) % pool.length];
            if (chosen.equals(lastSpokenQuip)) {
                for (String alt : pool) {
                    if (!alt.equals(lastSpokenQuip)) {
                        chosen = alt;
                        break;
                    }
                }
            }
        }
        lastSpokenQuip = chosen;
        showQuip(chosen, durationTicks);
    }

    private void showQuip(String miniMessage, int durationTicks) {
        if (rig != null && config.speechBubbles) {
            float y = resolveEffectiveState() == State.NAP ? 3.85f : 2.02f;
            rig.showSpeechBubble(toMM(miniMessage), durationTicks, config, y);
        }
    }

    // ==================== Layered Vanilla Rem Sound Design ====================

    private boolean hasNearbyListener(InstanceContainer instance, double radius) {
        double rSq = radius * radius;
        for (Player p : instance.getPlayers()) {
            if (p.isOnline() && p.getPosition().distanceSquared(currentPos) <= rSq) {
                return true;
            }
        }
        return false;
    }

    private void emitSound(InstanceContainer instance, SoundEvent sound, float volume, float pitch, double yOffset) {
        if (!config.soundsEnabled) {
            return;
        }
        instance.playSound(
                Sound.sound(sound, Sound.Source.NEUTRAL, volume, pitch),
                currentPos.x(), currentPos.y() + yOffset * config.scale, currentPos.z()
        );
    }

    private void stopSound(InstanceContainer instance, SoundEvent sound) {
        instance.stopSound(SoundStop.namedOnSource(sound, Sound.Source.NEUTRAL));
    }

    private void scheduleSound(int delayTicks, SoundEvent sound, float volume, float pitch, double yOffset) {
        if (!config.soundsEnabled) {
            return;
        }
        if (soundQueue.size() >= 36) {
            soundQueue.remove(0);
        }
        soundQueue.add(new ScheduledSound(Math.max(0, delayTicks), sound, volume, pitch, yOffset, false));
    }

    private void scheduleStopSound(int delayTicks, SoundEvent sound) {
        if (!config.soundsEnabled) {
            return;
        }
        if (soundQueue.size() >= 36) {
            soundQueue.remove(0);
        }
        soundQueue.add(new ScheduledSound(Math.max(0, delayTicks), sound, 0f, 1f, 0.0, true));
    }

    private void tickScheduledSounds(InstanceContainer instance) {
        if (soundQueue.isEmpty()) {
            return;
        }
        if (!config.soundsEnabled) {
            soundQueue.clear();
            return;
        }
        for (int i = soundQueue.size() - 1; i >= 0; i--) {
            ScheduledSound s = soundQueue.get(i);
            if (--s.ticksRemaining <= 0) {
                if (s.stop) {
                    stopSound(instance, s.sound);
                } else {
                    emitSound(instance, s.sound, s.volume, s.pitch, s.yOffset);
                }
                soundQueue.remove(i);
            }
        }
    }

    /** Right-click pet/hug while awake: soft pillow squish + affectionate familiar trill + dream sparkle. */
    private void playRemPetSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_WOOL_PLACE, 0.38f, 1.24f + rng.nextFloat() * 0.14f, 0.7);
        emitSound(instance, SoundEvent.ENTITY_ALLAY_AMBIENT_WITH_ITEM, 0.42f, 1.45f + rng.nextFloat() * 0.20f, 1.1);
        scheduleSound(2, SoundEvent.ENTITY_BABY_CAT_PURREOW, 0.34f, 1.50f + rng.nextFloat() * 0.22f, 1.0);
        scheduleSound(5, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.26f, 1.65f + rng.nextFloat() * 0.20f, 1.2);
    }

    /** Double-sneak crouch-boop: squeaky giggling chirp + playful fox bark + 2-note dream giggle chime. */
    private void playRemBoopSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.46f, 1.65f + rng.nextFloat() * 0.25f, 1.0);
        emitSound(instance, SoundEvent.ENTITY_ALLAY_ITEM_GIVEN, 0.40f, 1.55f + rng.nextFloat() * 0.20f, 1.1);
        scheduleSound(3, SoundEvent.ENTITY_FOX_AMBIENT, 0.30f, 1.72f + rng.nextFloat() * 0.20f, 1.0);
        scheduleSound(6, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.25f, 1.68f, 1.2);
        scheduleSound(9, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.22f, 2.00f, 1.3);
    }

    /** Woken up from sleep/nap: startled cute "Ai!" squeak + pillow ruffle + breathy sleepy yawn. */
    private void playRemWakeSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_FOX_AMBIENT, 0.38f, 1.74f + rng.nextFloat() * 0.18f, 1.0);
        emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.44f, 1.05f, 0.5);
        scheduleSound(4, SoundEvent.ENTITY_FOX_SLEEP, 0.42f, 1.30f + rng.nextFloat() * 0.15f, 1.0);
        scheduleSound(5, SoundEvent.ENTITY_HAPPY_GHAST_AMBIENT, 0.16f, 1.72f, 1.1);
        scheduleSound(9, SoundEvent.ENTITY_BABY_CAT_PURREOW, 0.30f, 1.25f, 1.0);
        scheduleSound(10, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.24f, 1.35f, 1.2);
    }

    /** Walking over to greet a player: bubbly 2-syllable familiar chatter + resonant sparkle. */
    private void playRemGreetSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.42f, 1.55f + rng.nextFloat() * 0.25f, 1.0);
        emitSound(instance, SoundEvent.ENTITY_ALLAY_AMBIENT_WITHOUT_ITEM, 0.38f, 1.42f + rng.nextFloat() * 0.20f, 1.1);
        scheduleSound(4, SoundEvent.ENTITY_FOX_AMBIENT, 0.28f, 1.62f + rng.nextFloat() * 0.20f, 1.0);
        scheduleSound(7, SoundEvent.BLOCK_AMETHYST_BLOCK_RESONATE, 0.22f, 1.50f, 1.1);
    }

    /** Soft familiar vocalization accompanying spontaneous idle mutterings. */
    private void playRemTalkChirp(InstanceContainer instance, ThreadLocalRandom rng) {
        if (rng.nextBoolean()) {
            emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.32f, 1.52f + rng.nextFloat() * 0.28f, 1.0);
        } else {
            emitSound(instance, SoundEvent.ENTITY_FOX_AMBIENT, 0.26f, 1.65f + rng.nextFloat() * 0.22f, 1.0);
        }
        scheduleSound(3, SoundEvent.ENTITY_ALLAY_AMBIENT_WITHOUT_ITEM, 0.24f, 1.40f + rng.nextFloat() * 0.25f, 1.0);
    }

    /** Curling up to sleep: fluffing pillow + cozy rustle + sleepy sigh + gentle 2-note descending lullaby. */
    private void playRemCurledSleepSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        if (!hasNearbyListener(instance, 18.0)) return;
        emitSound(instance, SoundEvent.BLOCK_WOOL_PLACE, 0.44f, 0.90f + rng.nextFloat() * 0.10f, 0.4);
        emitSound(instance, SoundEvent.ITEM_BUNDLE_INSERT, 0.34f, 1.15f, 0.5);
        scheduleSound(5, SoundEvent.ENTITY_FOX_SLEEP, 0.42f, 1.22f + rng.nextFloat() * 0.14f, 0.8);
        scheduleSound(6, SoundEvent.ENTITY_BABY_CAT_PURR, 0.30f, 1.22f, 0.8);
        scheduleSound(9, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.22f, 1.19f, 1.1);
        scheduleSound(14, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.18f, 0.94f, 1.1);
    }

    /** Giant floating pillow balloon nap: soft magical inflate puff + breezy lift + dreamy ascending chord. */
    private void playRemBalloonNapSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        if (!hasNearbyListener(instance, 20.0)) return;
        emitSound(instance, SoundEvent.ENTITY_PUFFER_FISH_BLOW_UP, 0.34f, 0.85f + rng.nextFloat() * 0.10f, 1.4);
        emitSound(instance, SoundEvent.ENTITY_BREEZE_INHALE, 0.22f, 1.45f, 1.5);
        emitSound(instance, SoundEvent.BLOCK_WOOL_FALL, 0.38f, 0.88f, 1.2);
        scheduleSound(4, SoundEvent.ENTITY_ALLAY_AMBIENT_WITH_ITEM, 0.32f, 1.20f + rng.nextFloat() * 0.15f, 1.8);
        scheduleSound(4, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.22f, 1.06f, 2.0);
        scheduleSound(8, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.22f, 1.33f, 2.2);
        scheduleSound(8, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.24f, 1.45f, 2.2);
        scheduleSound(12, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.20f, 1.59f, 2.4);
    }

    /** Periodic soft snore / sleepy purr while resting in SLEEP or NAP. */
    private void playRemSnoreOrPurrSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        if (rng.nextDouble() < 0.58) {
            emitSound(instance, SoundEvent.ENTITY_FOX_SLEEP, 0.35f, 1.12f + rng.nextFloat() * 0.20f, 0.8);
        } else {
            emitSound(instance, SoundEvent.ENTITY_BABY_CAT_PURR, 0.30f, 1.16f + rng.nextFloat() * 0.18f, 0.8);
        }
        if (rng.nextDouble() < 0.40) {
            scheduleSound(4, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.14f, 1.40f + rng.nextFloat() * 0.35f, 1.3);
        }
    }

    /** Surface-aware soft pitter-patter footsteps + subtle pajama cloth swish. */
    private void playRemFootstepSfx(InstanceContainer instance, boolean onSnow, ThreadLocalRandom rng) {
        if (onSnow) {
            emitSound(instance, SoundEvent.BLOCK_SNOW_STEP, 0.24f, 1.35f + rng.nextFloat() * 0.20f, 0.1);
            emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.14f, 1.28f + rng.nextFloat() * 0.15f, 0.2);
        } else {
            emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.22f, 1.22f + rng.nextFloat() * 0.20f, 0.1);
            emitSound(instance, SoundEvent.ENTITY_PARROT_STEP, 0.16f, 1.15f + rng.nextFloat() * 0.16f, 0.1);
        }
    }

    /** Gleeful snow-slide launch: breezy slide whoosh + crisp powder snow + excited familiar squeak! */
    private void playRemSlideStartSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        if (!hasNearbyListener(instance, 18.0)) return;
        emitSound(instance, SoundEvent.ENTITY_BREEZE_SLIDE, 0.30f, 1.50f + rng.nextFloat() * 0.12f, 0.3);
        emitSound(instance, SoundEvent.BLOCK_POWDER_SNOW_STEP, 0.40f, 1.32f + rng.nextFloat() * 0.16f, 0.1);
        emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.36f, 1.72f + rng.nextFloat() * 0.20f, 0.9);
    }

    /** Continuous soft snow-glide swoosh while sliding across snow/ice. */
    private void playRemSlideLoopSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_POWDER_SNOW_STEP, 0.24f, 1.25f + rng.nextFloat() * 0.25f, 0.1);
        emitSound(instance, SoundEvent.BLOCK_SNOW_FALL, 0.16f, 1.45f, 0.1);
    }

    /** Bouncy hop takeoff + plushie bell toy jingle (inspired by rem_foley_toy) + tiny familiar chirp. */
    private void playRemJumpSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_RABBIT_JUMP, 0.38f, 1.28f + rng.nextFloat() * 0.20f, 0.2);
        emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.24f, 1.38f, 0.2);
        emitSound(instance, SoundEvent.BLOCK_AMETHYST_CLUSTER_STEP, 0.14f, 1.85f + rng.nextFloat() * 0.15f, 0.7);
        if (rng.nextDouble() < 0.45) {
            emitSound(instance, SoundEvent.ENTITY_FOX_AMBIENT, 0.22f, 1.78f + rng.nextFloat() * 0.16f, 0.9);
        }
    }

    /** Soft pillow-cushioned hop landing. */
    private void playRemLandSfx(InstanceContainer instance, boolean onSnow, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_WOOL_FALL, 0.34f, 1.10f + rng.nextFloat() * 0.15f, 0.1);
        if (onSnow) {
            emitSound(instance, SoundEvent.BLOCK_SNOW_FALL, 0.26f, 1.30f, 0.1);
        }
    }

    /** Curious landmark inspection: two inquisitive little sniffs + delighted shiny-discovery chirp! */
    private void playRemInspectSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        if (!hasNearbyListener(instance, 16.0)) return;
        emitSound(instance, SoundEvent.ENTITY_FOX_SNIFF, 0.44f, 1.42f + rng.nextFloat() * 0.14f, 0.9);
        scheduleSound(5, SoundEvent.ENTITY_FOX_SNIFF, 0.38f, 1.58f + rng.nextFloat() * 0.14f, 0.9);
        scheduleSound(10, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.32f, 1.65f + rng.nextFloat() * 0.20f, 1.0);
        scheduleSound(10, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.24f, 1.55f, 1.1);
    }

    /** Subtle ambient crackle from Rem's little glowing emerald candle. */
    private void playRemCandleAmbientSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_CANDLE_AMBIENT, 0.24f, 1.10f + rng.nextFloat() * 0.15f, 0.85);
    }

    /**
     * Stage 1: Vanilla-soft horizontal entity push when brushing into Rem.
     * Stage 2: If a player camps inside or on top of Rem (~1.1s), triggers Rem's full 3-phase
     * Deadlock Heavy Melee ({@code melee_start -> melee_dash -> melee_hit}) with Deadlock-imitated
     * charge, pillow-toss swoosh, and heavy mace+pillow impact slam!
     */
    private void tickPlayerCollisions(InstanceContainer instance) {
        if (!config.playerCollisions) {
            if (!crowdingTicks.isEmpty()) {
                crowdingTicks.clear();
            }
            return;
        }
        // Let active Heavy Melee windup/lunge play cleanly without Stage 1 jittering the target away early
        if (state == State.HEAVY_MELEE) {
            return;
        }
        collisionTick++;

        double scale = config.scale;
        double radius = 0.62 * scale;
        double radiusSq = radius * radius;
        double minY = currentPos.y() - 0.35;
        double maxY = currentPos.y() + 1.65 * scale;

        Set<UUID> overlappingNow = null;
        for (Player player : instance.getPlayers()) {
            if (!player.isOnline() || player.getGameMode() == GameMode.SPECTATOR || player.isFlying()) {
                continue;
            }
            Pos pp = player.getPosition();
            if (pp.y() < minY || pp.y() > maxY) {
                continue;
            }
            double dx = pp.x() - currentPos.x();
            double dz = pp.z() - currentPos.z();
            double distSq = dx * dx + dz * dz;
            if (distSq >= radiusSq) {
                continue;
            }

            UUID id = player.getUuid();
            if (overlappingNow == null) {
                overlappingNow = new HashSet<>();
            }
            overlappingNow.add(id);

            int ticks = crowdingTicks.getOrDefault(id, 0) + 1;
            crowdingTicks.put(id, ticks);

            double dist = Math.sqrt(distSq);
            double nx;
            double nz;
            if (dist > 0.08) {
                nx = dx / dist;
                nz = dz / dist;
            } else {
                double rad = Math.toRadians(currentYawDeg);
                nx = Math.sin(rad);
                nz = Math.cos(rad);
            }

            if (ticks >= 22) {
                // Stage 2 (~1.1s standing inside/on top of Rem): unleash Deadlock Heavy Melee!
                crowdingTicks.put(id, 0);
                long now = System.currentTimeMillis();
                if ("auto".equals(config.forcedAnimation) && (now - lastPillowBopMs) > 2200L) {
                    lastPillowBopMs = now;
                    startHeavyMelee(instance, player, nx, nz);
                    return;
                } else {
                    // Fallback when forcedAnimation locks pose or during brief cooldown: instant knockback
                    boolean standingOnTop = (pp.y() - currentPos.y()) > 0.35;
                    player.setVelocity(new Vec(nx * 10.5, standingOnTop ? 6.6 : 5.6, nz * 10.5));
                    if ((now - lastPillowBopMs) > 2200L) {
                        lastPillowBopMs = now;
                        playRemHeavyMeleeImpactSfx(instance, ThreadLocalRandom.current());
                    }
                }
            } else if (player.isOnGround() && (collisionTick & 1) == 0) {
                // Stage 1: Vanilla-soft horizontal entity push (~0.04..0.09 b/t, zero vertical hop)
                double overlap = Math.max(0.0, 1.0 - (dist / radius));
                double speedBps = 0.85 + 0.95 * overlap;
                player.setVelocity(new Vec(nx * speedBps, 0.0, nz * speedBps));
            }
        }

        // Decay crowding counters for players who stepped off Rem
        if (!crowdingTicks.isEmpty()) {
            var it = crowdingTicks.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Integer> e = it.next();
                if (overlappingNow == null || !overlappingNow.contains(e.getKey())) {
                    int next = e.getValue() - 2;
                    if (next <= 0) {
                        it.remove();
                    } else {
                        e.setValue(next);
                    }
                }
            }
        }
    }

    /** Starts Rem's 3-phase Deadlock Heavy Melee (32 ticks = 1.60s: charge -> lunge -> heavy pillow slam). */
    private void startHeavyMelee(InstanceContainer instance, Player target, double nx, double nz) {
        clearHop();
        clearNavigation();
        clearDoorPlay();
        inspectDoubleTakeTicks = 0;
        this.heavyMeleeTick = 0;
        this.heavyMeleeTargetUuid = target.getUuid();
        this.heavyMeleeHitAnyone = false;
        this.heavyMeleeDirX = nx;
        this.heavyMeleeDirZ = nz;
        this.currentYawDeg = (float) Math.toDegrees(Math.atan2(nx, nz));

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        transitionTo(State.HEAVY_MELEE, 32);
        showRandomQuip(BUMP_QUIPS, 60, rng);
        playRemHeavyMeleeChargeSfx(instance, rng);
    }

    /**
     * Drives Rem's 1.60s Deadlock Heavy Melee choreography synchronized frame-for-frame with the baked
     * {@code heavy_melee} clip ({@code melee_start -> melee_dash -> melee_hit}) and Deadlock audio:
     * <ul>
     *   <li>Ticks 0..8: crouched windup &amp; rising spirit-charge glow</li>
     *   <li>Tick 9..14: charged release ("SHING!" + wind burst + pillow toss whoosh) &amp; forward lunge</li>
     *   <li>Tick 15: heavy melee impact slam (mace+pillow boom + launch of any camper still in range!)</li>
     *   <li>Tick 29: soft landing from Rem's pillow recoil flip</li>
     * </ul>
     */
    private void tickHeavyMelee(InstanceContainer instance, ThreadLocalRandom rng) {
        int t = heavyMeleeTick++;
        double scale = config.scale;

        // Track target camper smoothly during windup (ticks 0..8)
        if (t <= 8) {
            Player target = heavyMeleeTargetUuid != null ? findPlayerByUuid(instance, heavyMeleeTargetUuid) : null;
            if (target != null && target.isOnline()) {
                double dx = target.getPosition().x() - currentPos.x();
                double dz = target.getPosition().z() - currentPos.z();
                double d = Math.hypot(dx, dz);
                if (d > 0.08 && d < 6.0) {
                    heavyMeleeDirX = dx / d;
                    heavyMeleeDirZ = dz / d;
                    float wantYaw = (float) Math.toDegrees(Math.atan2(heavyMeleeDirX, heavyMeleeDirZ));
                    currentYawDeg = approachAngle(currentYawDeg, wantYaw, 28.0f);
                }
            }
            if ((t % 2) == 0) {
                instance.sendGroupedPacket(new ParticlePacket(
                        Particle.GLOW,
                        false, false,
                        currentPos.x() + heavyMeleeDirX * 0.25, currentPos.y() + 0.85 * scale, currentPos.z() + heavyMeleeDirZ * 0.25,
                        0.28f, 0.24f, 0.28f,
                        0.02f, 3
                ));
            }
            if (t == 6) {
                instance.sendGroupedPacket(new ParticlePacket(
                        Particle.ELECTRIC_SPARK,
                        false, false,
                        currentPos.x(), currentPos.y() + 1.0 * scale, currentPos.z(),
                        0.32f, 0.25f, 0.32f,
                        0.08f, 6
                ));
            }
        }

        // Tick 9 (0.45s): Charged Heavy Melee RELEASE -> lunge + Deadlock "SHING + WIND + PILLOW WHOOSH"!
        if (t == 9) {
            playRemHeavyMeleeDashSfx(instance, rng);
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.SMALL_GUST,
                    false, false,
                    currentPos.x() - heavyMeleeDirX * 0.25, currentPos.y() + 0.75 * scale, currentPos.z() - heavyMeleeDirZ * 0.25,
                    0.18f, 0.15f, 0.18f,
                    0.04f, 2
            ));
        }

        // Ticks 9..14: Smooth forward lunge (~0.5..0.95m gap-closer) strictly clamped to walkable floor!
        if (t >= 9 && t <= 14) {
            double step = 0.085;
            Player lungeTarget = heavyMeleeTargetUuid != null ? findPlayerByUuid(instance, heavyMeleeTargetUuid) : null;
            if (lungeTarget != null && lungeTarget.isOnline()) {
                double remDist = Math.hypot(
                        lungeTarget.getPosition().x() - currentPos.x(),
                        lungeTarget.getPosition().z() - currentPos.z()
                );
                if (remDist > 1.35 && remDist < 4.5) {
                    step = Math.min(0.165, (remDist - 0.85) / 6.0);
                    step = Math.max(0.085, step);
                }
            }
            double nx = currentPos.x() + heavyMeleeDirX * step;
            double nz = currentPos.z() + heavyMeleeDirZ * step;
            Double nextY = findWalkableSurfaceAt(instance, (int) Math.floor(nx), currentPos.y(), (int) Math.floor(nz));
            if (nextY != null) {
                double stepDy = nextY - currentPos.y();
                // Allow stepping up a half-slab/stair (<= +0.55) or lunging down a porch/stair step (>= -1.15)
                if (stepDy >= -1.15 && stepDy <= 0.55) {
                    currentPos = new Pos(nx, nextY, nz);
                    syncMovementEntities(instance, State.HEAVY_MELEE, true);
                }
            }
            if ((t & 1) == 1) {
                instance.sendGroupedPacket(new ParticlePacket(
                        Particle.CLOUD,
                        false, false,
                        currentPos.x() - heavyMeleeDirX * 0.30, currentPos.y() + 0.35 * scale, currentPos.z() - heavyMeleeDirZ * 0.30,
                        0.15f, 0.08f, 0.15f,
                        0.02f, 2
                ));
            }
        }

        // Tick 15 (0.75s): HEAVY MELEE IMPACT SLAM!
        if (t == 15) {
            playRemHeavyMeleeImpactSfx(instance, rng);
            double hitX = currentPos.x() + heavyMeleeDirX * 0.55 * scale;
            double hitY = currentPos.y() + 0.90 * scale;
            double hitZ = currentPos.z() + heavyMeleeDirZ * 0.55 * scale;

            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.GUST, false, false, hitX, hitY, hitZ, 0.10f, 0.10f, 0.10f, 0.0f, 1
            ));
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.SWEEP_ATTACK, false, false, hitX, hitY, hitZ, 0.0f, 0.0f, 0.0f, 0.0f, 1
            ));
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.CLOUD, false, false, hitX, hitY, hitZ, 0.34f, 0.25f, 0.34f, 0.07f, 10
            ));
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.CRIT, false, false, hitX, hitY, hitZ, 0.30f, 0.24f, 0.30f, 0.15f, 8
            ));

            // Knock back anyone whose 3D body ([feet..head]) overlaps the Heavy Melee slam zone
            // (works symmetrically when punching Rem from lower or upper stairs/ledges!)
            double hitRadius = 2.45 * scale;
            double hitRadiusSq = hitRadius * hitRadius;
            double maxVerticalGap = 1.45 * scale;
            for (Player p : instance.getPlayers()) {
                if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR || p.isFlying()) {
                    continue;
                }
                Pos pp = p.getPosition();
                double closestPlayerY = Math.max(pp.y(), Math.min(pp.y() + 1.80, hitY));
                if (Math.abs(closestPlayerY - hitY) > maxVerticalGap) {
                    continue;
                }
                double hdx = pp.x() - hitX;
                double hdz = pp.z() - hitZ;
                if (hdx * hdx + hdz * hdz > hitRadiusSq) {
                    continue;
                }
                double dx = pp.x() - currentPos.x();
                double dz = pp.z() - currentPos.z();
                double d = Math.hypot(dx, dz);
                double kx = d > 0.15 ? (dx / d) * 0.55 + heavyMeleeDirX * 0.45 : heavyMeleeDirX;
                double kz = d > 0.15 ? (dz / d) * 0.55 + heavyMeleeDirZ * 0.45 : heavyMeleeDirZ;
                double kn = Math.hypot(kx, kz);
                if (kn > 1e-4) {
                    kx /= kn;
                    kz /= kn;
                }
                p.setVelocity(new Vec(kx * 11.2, 6.8, kz * 11.2));
                crowdingTicks.put(p.getUuid(), 0);
                heavyMeleeHitAnyone = true;
            }
        }

        // Tick 29 (1.45s): Soft pillow-padded landing + Dodge Recognition if target cleanly sidestepped!
        if (t == 29) {
            if (hasNearbyListener(instance, 16.0)) {
                playRemLandSfx(instance, isSnowyOrIcy(instance, currentPos), rng);
            }
            if (!heavyMeleeHitAnyone && heavyMeleeTargetUuid != null) {
                Player dodger = findPlayerByUuid(instance, heavyMeleeTargetUuid);
                if (dodger != null && dodger.isOnline() && dodger.getGameMode() != GameMode.SPECTATOR) {
                    double d2 = dodger.getPosition().distanceSquared(currentPos);
                    if (d2 >= 2.3 * 2.3 && d2 <= 9.5 * 9.5) {
                        faceToward(dodger.getPosition());
                        showRandomQuip(DODGE_QUIPS, 60, rng);
                        playRemTalkChirp(instance, rng);
                    }
                }
            }
        }

        if (--stateTicksLeft <= 0) {
            heavyMeleeTargetUuid = null;
            transitionTo(State.IDLE, rng.nextInt(45, 95));
        }
    }

    /**
     * Deadlock Heavy Melee Phase 1 (Windup): rising spirit-charge resonance + breeze inhale + pillow hoist,
     * cleanly gated with {@link SoundStop} so long Nether/crystal tails cut right on release &amp; impact.
     */
    private void playRemHeavyMeleeChargeSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_RESPAWN_ANCHOR_CHARGE, 0.36f, 1.55f, 0.9);
        emitSound(instance, SoundEvent.ENTITY_BREEZE_INHALE, 0.36f, 1.25f, 0.9);
        emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.48f, 0.85f, 0.6);
        emitSound(instance, SoundEvent.ITEM_BUNDLE_INSERT, 0.36f, 0.90f, 0.6);
        scheduleSound(3, SoundEvent.BLOCK_AMETHYST_BLOCK_RESONATE, 0.35f, 1.35f, 1.0);
        scheduleSound(4, SoundEvent.ENTITY_FOX_AMBIENT, 0.30f, 1.55f + rng.nextFloat() * 0.12f, 1.0);
        scheduleSound(6, SoundEvent.BLOCK_AMETHYST_BLOCK_CHIME, 0.38f, 1.78f, 1.1);
        scheduleSound(7, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.28f, 1.59f, 1.1);
        scheduleStopSound(9, SoundEvent.BLOCK_RESPAWN_ANCHOR_CHARGE);
        scheduleStopSound(15, SoundEvent.BLOCK_AMETHYST_BLOCK_RESONATE);
    }

    /**
     * Deadlock Heavy Melee Phase 2 (Release/Dash): imitates {@code charged_melee_full} (1321Hz metallic
     * transient gated via {@link SoundStop} + 4927Hz wind burst) layered with {@code rem_foley_pillow_toss_01..07}
     * (+6dB heavy cloth whoosh) and Rem's fierce heavy melee effort cry!
     */
    private void playRemHeavyMeleeDashSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_BELL_USE, 0.28f, 1.85f, 1.0);
        scheduleStopSound(5, SoundEvent.BLOCK_BELL_USE);
        emitSound(instance, SoundEvent.ITEM_TRIDENT_THROW, 0.55f, 1.30f, 0.9);
        emitSound(instance, SoundEvent.ENTITY_BREEZE_WIND_BURST, 0.55f, 1.35f, 0.9);
        emitSound(instance, SoundEvent.ENTITY_PHANTOM_FLAP, 0.50f, 1.35f, 0.8);
        emitSound(instance, SoundEvent.BLOCK_WOOL_BREAK, 0.60f, 0.90f + rng.nextFloat() * 0.10f, 0.8);
        emitSound(instance, SoundEvent.ENTITY_AXOLOTL_IDLE_AIR, 0.44f, 1.78f + rng.nextFloat() * 0.14f, 1.0);
        scheduleSound(1, SoundEvent.ENTITY_FOX_AMBIENT, 0.38f, 1.90f, 1.0);
    }

    /**
     * Deadlock Heavy Melee Phase 3 (Impact Slam): imitates {@code charged_melee_full} (60-120Hz booming
     * sub-bass crunch, tail-gated cleanly with {@link SoundStop}) layered with
     * {@code familiar_melee_sweetener_01..04} (deep muffled pillow thud + springy cushion rebound)!
     */
    private void playRemHeavyMeleeImpactSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ITEM_MACE_SMASH_GROUND, 0.55f, 1.18f + rng.nextFloat() * 0.08f, 0.8);
        scheduleStopSound(13, SoundEvent.ITEM_MACE_SMASH_GROUND);
        emitSound(instance, SoundEvent.ENTITY_PLAYER_ATTACK_KNOCKBACK, 0.78f, 0.85f, 0.9);
        emitSound(instance, SoundEvent.BLOCK_WOOL_BREAK, 0.72f, 0.68f, 0.8);
        emitSound(instance, SoundEvent.BLOCK_WOOL_FALL, 0.66f, 0.65f, 0.7);
        scheduleSound(2, SoundEvent.ENTITY_PUFFER_FISH_BLOW_UP, 0.30f, 0.95f, 0.9);
        scheduleSound(2, SoundEvent.BLOCK_WOOL_HIT, 0.42f, 0.80f, 0.8);
    }

    /**
     * Soft stuffed-plushie squish + cute squeaky-toy squeak when punched (inspired by {@code rem_foley_toy}).
     */
    private void playRemPunchPlushSqueakSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.BLOCK_WOOL_PLACE, 0.62f, 0.92f + rng.nextFloat() * 0.12f, 0.85);
        emitSound(instance, SoundEvent.BLOCK_SPONGE_PLACE, 0.44f, 1.25f + rng.nextFloat() * 0.13f, 0.85);
        emitSound(instance, SoundEvent.ENTITY_PUFFER_FISH_BLOW_OUT, 0.22f, 1.48f + rng.nextFloat() * 0.14f, 0.90);
        emitSound(instance, SoundEvent.ENTITY_RABBIT_HURT, 0.42f, 1.70f + rng.nextFloat() * 0.20f, 1.00);
        emitSound(instance, SoundEvent.ENTITY_AXOLOTL_HURT, 0.32f, 1.74f + rng.nextFloat() * 0.18f, 1.00);
        scheduleSound(1, SoundEvent.ENTITY_BAT_AMBIENT, 0.14f, 1.58f + rng.nextFloat() * 0.20f, 1.05);
    }

    /** Quick startled hop squeak when sprinted at or shown a weapon. */
    private void playRemStartleSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_FOX_AMBIENT, 0.36f, 1.82f + rng.nextFloat() * 0.14f, 1.0);
        emitSound(instance, SoundEvent.BLOCK_WOOL_STEP, 0.30f, 1.32f, 0.3);
    }

    /** Grumpy little huff when glaring at someone on Rem's grudge list. */
    private void playRemGrudgeHuffSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_CAT_HISS, 0.16f, 1.75f + rng.nextFloat() * 0.15f, 1.0);
        emitSound(instance, SoundEvent.ENTITY_FOX_AMBIENT, 0.28f, 1.30f + rng.nextFloat() * 0.12f, 0.95);
    }

    /** Sleepy mid-walk yawn when Rem's drowsy meter is high. */
    private void playRemYawnSfx(InstanceContainer instance, ThreadLocalRandom rng) {
        emitSound(instance, SoundEvent.ENTITY_FOX_SLEEP, 0.42f, 1.24f + rng.nextFloat() * 0.14f, 0.95);
        scheduleSound(4, SoundEvent.ENTITY_HAPPY_GHAST_AMBIENT, 0.14f, 1.65f, 1.0);
    }

    private void spawnHeartParticles(InstanceContainer instance) {
        instance.sendGroupedPacket(new ParticlePacket(
                Particle.HEART,
                false,
                false,
                currentPos.x(), currentPos.y() + 1.45 * config.scale, currentPos.z(),
                0.25f, 0.2f, 0.25f,
                0.02f,
                4
        ));
    }

    private void tickCleanParticles(InstanceContainer instance) {
        particleTick++;
        State eff = resolveEffectiveState();
        double scale = config.scale;

        // Crisp snow spray while snow-sliding
        if (eff == State.SLIDE && (particleTick % 3) == 0) {
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.SNOWFLAKE,
                    false,
                    false,
                    currentPos.x(), currentPos.y() + 0.12 * scale, currentPos.z(),
                    0.22f, 0.06f, 0.22f,
                    0.02f,
                    2
            ));
        }

        // Cute floating musical note above Rem's head while whistling/humming a GMUS song
        if (hummingManager.isPlaying() && (particleTick % 16) == 0) {
            instance.sendGroupedPacket(new ParticlePacket(
                    Particle.NOTE,
                    false,
                    false,
                    currentPos.x(), currentPos.y() + 1.58 * scale, currentPos.z(),
                    0.22f, 0.14f, 0.22f,
                    0.5f,
                    1
            ));
        }

        // Cozy dream sparkle / lullaby mote drifting softly above Rem while curled up asleep or balloon-napping
        if ((eff == State.SLEEP || eff == State.NAP) && (particleTick % 34) == 0) {
            double dy = (eff == State.NAP ? 3.25 : 1.25) * scale;
            Particle dreamParticle = ((particleTick / 34) % 3 == 0) ? Particle.NOTE : Particle.END_ROD;
            instance.sendGroupedPacket(new ParticlePacket(
                    dreamParticle,
                    false,
                    false,
                    currentPos.x(), currentPos.y() + dy, currentPos.z(),
                    0.20f, 0.12f, 0.20f,
                    0.015f,
                    1
            ));
        }
    }

    // ==================== Deterministic Warm-Spot Discovery ====================

    /**
     * Deterministically scans all loaded blocks within {@code wanderRadius} around {@code homePos}
     * to catalog every campfire, fireplace, lit furnace, candle, lantern, torch, and warm glow block
     * along with a safe standable floor tile right next to (or underneath) each heat source.
     */
    private void scanWarmSpots(InstanceContainer instance) {
        warmSpots.clear();
        interactableDoors.clear();
        warmSpotsScanned = true;

        int rad = Math.min(38, Math.max(8, (int) Math.floor(config.wanderRadius)));
        int hx = homePos.blockX();
        int hy = homePos.blockY();
        int hz = homePos.blockZ();
        int minY = Math.max(1, hy - 8);
        int maxY = Math.min(250, hy + 14);
        int radSq = rad * rad;

        List<WarmSpot> raw = new ArrayList<>();
        Set<Long> seenDoorBlocks = new HashSet<>();
        for (int bx = hx - rad; bx <= hx + rad; bx++) {
            for (int bz = hz - rad; bz <= hz + rad; bz++) {
                int ddx = bx - hx;
                int ddz = bz - hz;
                if (ddx * ddx + ddz * ddz > radSq) continue;
                if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) continue;

                for (int by = minY; by <= maxY; by++) {
                    Block b = instance.getBlock(bx, by, bz);

                    // Collect player-permitted interactive doors (lower half only, pairing double-doors cleanly!)
                    if (regionManager != null && interactableDoors.size() < 32
                            && canRemInteractWithDoor(b, bx, by, bz)
                            && !"upper".equals(b.getProperty("half"))) {
                        long doorKey = packCell(bx, by, bz);
                        if (seenDoorBlocks.add(doorKey)) {
                            Pos paired = null;
                            int[][] ortho = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                            for (int[] o : ortho) {
                                int px = bx + o[0];
                                int pz = bz + o[1];
                                if (!instance.isChunkLoaded(px >> 4, pz >> 4)) continue;
                                Block nb = instance.getBlock(px, by, pz);
                                if (nb.key().equals(b.key()) && canRemInteractWithDoor(nb, px, by, pz)
                                        && !"upper".equals(nb.getProperty("half"))) {
                                    paired = new Pos(px + 0.5, by, pz + 0.5);
                                    seenDoorBlocks.add(packCell(px, by, pz));
                                    break;
                                }
                            }
                            Pos standNearDoor = findStandableAdjacent(instance, bx, by, bz);
                            if (standNearDoor != null) {
                                interactableDoors.add(new InteractableDoor(
                                        standNearDoor,
                                        new Pos(bx + 0.5, by, bz + 0.5),
                                        paired
                                ));
                            }
                        }
                    }

                    int warmth = warmthScore(b);
                    if (warmth <= 0) continue;

                    Pos stand = findStandableNearWarmBlock(instance, bx, by, bz);
                    if (stand == null) continue;

                    boolean sheltered = isSheltered(instance, stand);
                    int totalScore = warmth + (sheltered ? 4 : 0);
                    raw.add(new WarmSpot(
                            stand,
                            new Pos(bx + 0.5, by + 0.5, bz + 0.5),
                            totalScore,
                            sheltered,
                            b.key().value()
                    ));
                }
            }
        }

        // Highest warmth/coziness first, deduplicated within 3.2 blocks so each fireplace/lantern is 1 clean spot
        raw.sort(Comparator.comparingInt(WarmSpot::warmthScore).reversed());
        for (WarmSpot candidate : raw) {
            boolean tooClose = false;
            for (WarmSpot kept : warmSpots) {
                if (kept.standPos.distanceSquared(candidate.standPos) < 3.2 * 3.2) {
                    tooClose = true;
                    break;
                }
            }
            if (!tooClose) {
                warmSpots.add(candidate);
                if (warmSpots.size() >= 64) {
                    break;
                }
            }
        }
        LOGGER.info("Rem discovered {} cozy warm nap spots and {} player-interactive doors within {}m of home.",
                warmSpots.size(), interactableDoors.size(), rad);
    }

    private @Nullable WarmSpot pickWarmNapSpot(InstanceContainer instance, ThreadLocalRandom rng) {
        if (warmSpots.isEmpty()) return null;

        // Score spots by warmth + shelter - distance penalty, avoiding repeating the exact same spot twice in a row
        List<WarmSpot> ranked = new ArrayList<>(warmSpots.size());
        for (WarmSpot ws : warmSpots) {
            if (ws == lastNappedWarmSpot && warmSpots.size() > 1) continue;
            double dist = Math.sqrt(ws.standPos.distanceSquared(currentPos));
            if (dist > 34.0) continue;
            ranked.add(ws);
        }
        if (ranked.isEmpty()) {
            ranked.addAll(warmSpots);
        }
        boolean night = isNight(instance);
        ranked.sort(Comparator.comparingDouble((WarmSpot ws) -> {
            double dist = Math.sqrt(ws.standPos.distanceSquared(currentPos));
            double shelterBonus = (night && ws.sheltered) ? 9.0 : 0.0;
            return ws.warmthScore * 2.2 + shelterBonus - dist * 0.45;
        }).reversed());

        // Pick randomly among the top 5 coziest reachable spots for organic variety!
        int poolSize = Math.min(5, ranked.size());
        for (int tries = 0; tries < poolSize; tries++) {
            WarmSpot pick = ranked.get(rng.nextInt(poolSize));
            if (instance.isChunkLoaded(pick.standPos.blockX() >> 4, pick.standPos.blockZ() >> 4)) {
                return pick;
            }
        }
        return ranked.get(0);
    }

    private static int warmthScore(Block block) {
        if (block.air()) return 0;
        String key = block.key().value();
        if (key.equals("campfire") || key.equals("soul_campfire")) {
            return "false".equals(block.getProperty("lit")) ? 0 : 12;
        }
        if (key.equals("fire") || key.equals("soul_fire")) {
            return 12;
        }
        if (key.equals("furnace") || key.equals("smoker") || key.equals("blast_furnace")) {
            return "true".equals(block.getProperty("lit")) ? 11 : 0;
        }
        if (key.endsWith("candle") || key.endsWith("candle_cake")) {
            return "true".equals(block.getProperty("lit")) ? 9 : 0;
        }
        if (key.equals("lantern") || key.equals("soul_lantern")) {
            return 7;
        }
        if (key.equals("torch") || key.equals("wall_torch") || key.equals("soul_torch") || key.equals("soul_wall_torch")
                || key.equals("jack_o_lantern")) {
            return 6;
        }
        if (key.equals("magma_block")) {
            return 6;
        }
        if (key.equals("glowstone") || key.equals("shroomlight") || key.equals("sea_lantern")) {
            return 3;
        }
        if (key.equals("redstone_lamp") && "true".equals(block.getProperty("lit"))) {
            return 4;
        }
        return 0;
    }

    /**
     * Finds a safe standable floor tile right next to a ground fireplace/campfire or directly
     * underneath a hanging street lantern (projecting down up to 7 blocks!).
     */
    private static @Nullable Pos findStandableNearWarmBlock(InstanceContainer instance, int bx, int by, int bz) {
        // Ring offsets: directly beneath (for hanging lanterns), then adjacent 1-2 blocks (for ground campfires/fireplaces)
        int[][] offsets = {
                {0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {1, -1}, {-1, 1}, {-1, -1},
                {2, 0}, {-2, 0}, {0, 2}, {0, -2}
        };
        for (int[] off : offsets) {
            int tx = bx + off[0];
            int tz = bz + off[1];
            if (!instance.isChunkLoaded(tx >> 4, tz >> 4)) continue;
            // Scan downward from heat source height down to by - 7 (catches 4-6 block tall lamp posts!)
            for (int ty = by; ty >= Math.max(1, by - 7); ty--) {
                Double surfY = getExactStandableSurfaceY(instance, tx, ty, tz);
                if (surfY != null) {
                    // Make sure this standable tile is NOT directly on top of a hazard block
                    Block floorBlk = instance.getBlock(tx, (int) Math.floor(surfY - 0.05), tz);
                    if (isHazardBlock(floorBlk)) continue;
                    return new Pos(tx + 0.5, surfY, tz + 0.5);
                }
            }
        }
        return null;
    }

    private static boolean isSheltered(InstanceContainer instance, Pos standPos) {
        int bx = standPos.blockX();
        int by = (int) Math.floor(standPos.y());
        int bz = standPos.blockZ();
        for (int dy = 2; dy <= 7; dy++) {
            Block b = instance.getBlock(bx, by + dy, bz);
            if (!b.air() && b.solid()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBalloonHeadroom(InstanceContainer instance, Pos standPos) {
        int bx = standPos.blockX();
        int by = (int) Math.floor(standPos.y() + 0.1);
        int bz = standPos.blockZ();
        for (int dy = 1; dy <= 4; dy++) {
            if (!isHeadPassable(instance.getBlock(bx, by + dy, bz))) {
                return false;
            }
        }
        return true;
    }

    // ==================== Upgraded Stair/Slab/Snow-Aware 3D A* Pathfinder ====================

    private record Node(int x, int yKey, int z, double surfY, double g, double f, @Nullable Node parent) {
    }

    /**
     * Stair-, slab-, multi-layer-snow-, and open-door-aware 3D Grid A* pathfinder with
     * line-of-sight string-pulling for silky-smooth lobby exploration (up to 750 expansions).
     */
    private @Nullable List<Pos> findPathAStar(
            InstanceContainer instance,
            Pos start,
            Pos goal,
            double goalTolerance
    ) {
        int sx = start.blockX();
        int sz = start.blockZ();
        Double startSurf = findWalkableSurfaceAt(instance, sx, start.y(), sz, regionManager);
        double sY = startSurf != null ? startSurf : start.y();
        int sKey = quantizeYKey(sY);

        int gx = goal.blockX();
        int gz = goal.blockZ();
        Double goalSurf = findWalkableSurfaceAt(instance, gx, goal.y(), gz, regionManager);
        double gY = goalSurf != null ? goalSurf : goal.y();

        double tolSq = goalTolerance * goalTolerance;
        if ((sx - gx) * (sx - gx) + (sz - gz) * (sz - gz) <= tolSq && Math.abs(sY - gY) <= 2.2) {
            return List.of();
        }

        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<Long, Double> bestG = new HashMap<>(512);

        Node startNode = new Node(sx, sKey, sz, sY, 0.0, heuristic(sx, sY, sz, gx, gY, gz), null);
        open.add(startNode);
        bestG.put(packCell(sx, sKey, sz), 0.0);

        Node closest = startNode;
        double closestScore = (sx - gx) * (sx - gx) + (sz - gz) * (sz - gz) + (sY - gY) * (sY - gY) * 2.5;

        int expanded = 0;
        while (!open.isEmpty() && expanded < ASTAR_MAX_EXPANSIONS) {
            Node cur = open.poll();
            long cKey = packCell(cur.x, cur.yKey, cur.z);
            Double knownG = bestG.get(cKey);
            if (knownG != null && cur.g > knownG + 1e-6) {
                continue;
            }
            expanded++;

            double dSq = (cur.x - gx) * (cur.x - gx) + (cur.z - gz) * (cur.z - gz);
            if (dSq <= tolSq && Math.abs(cur.surfY - gY) <= 2.2) {
                return smoothPath(instance, reconstructWaypoints(cur), regionManager);
            }
            double score3D = dSq + (cur.surfY - gY) * (cur.surfY - gY) * 2.5;
            if (score3D < closestScore) {
                closestScore = score3D;
                closest = cur;
            }

            for (int[] d : DIRS_8) {
                int nx = cur.x + d[0];
                int nz = cur.z + d[1];
                if (!instance.isChunkLoaded(nx >> 4, nz >> 4)) continue;

                Double nextSurf = findWalkableSurfaceAt(instance, nx, cur.surfY, nz, regionManager);
                if (nextSurf == null) continue;

                double dy = nextSurf - cur.surfY;
                // Diagonal corner clearance: both orthogonal flanks must be passable at compatible height
                boolean diag = (d[0] != 0 && d[1] != 0);
                if (diag) {
                    Double sideA = findWalkableSurfaceAt(instance, cur.x + d[0], cur.surfY, cur.z, regionManager);
                    Double sideB = findWalkableSurfaceAt(instance, cur.x, cur.surfY, cur.z + d[1], regionManager);
                    if (sideA == null || sideB == null
                            || Math.abs(sideA - cur.surfY) > 1.05
                            || Math.abs(sideB - cur.surfY) > 1.05) {
                        continue;
                    }
                }

                // Climbing a tall step (> 0.55) requires extra ceiling clearance above current tile
                int ceilY = (int) Math.floor(cur.surfY) + 2;
                if (dy > 0.55 && !isHeadPassable(instance.getBlock(cur.x, ceilY, cur.z), cur.x, ceilY, cur.z, regionManager)) {
                    continue;
                }

                double stepCost = diag ? 1.414 : 1.0;
                if (dy > 0.55) {
                    stepCost += 0.35; // full jump step
                } else if (dy > 0.05) {
                    stepCost += 0.10; // smooth stair/slab climb
                } else if (dy < -0.55) {
                    stepCost += 0.20 * Math.abs(dy);
                }

                // Slight extra cost to open a closed player-permitted door so Rem only uses it when going through
                int footY = (int) Math.floor(nextSurf + 0.15);
                Block atFoot = instance.getBlock(nx, footY, nz);
                if (atFoot.key().value().endsWith("_door") && !"true".equals(atFoot.getProperty("open"))) {
                    stepCost += 0.45;
                }

                // Gentle aesthetic preference for snow, paths, wooden walkways, and stairs
                Block floorBlock = instance.getBlock(nx, (int) Math.floor(nextSurf - 0.05), nz);
                String fk = floorBlock.key().value();
                if (fk.contains("snow") || fk.contains("planks") || fk.contains("path") || fk.endsWith("_stairs")) {
                    stepCost *= 0.94;
                }
                // Wall-margin preference so Rem naturally centers himself in corridors & avoids hugging walls
                int waistY = (int) Math.floor(nextSurf + 0.35);
                if (!isHeadPassable(instance.getBlock(nx + 1, waistY, nz))
                        || !isHeadPassable(instance.getBlock(nx - 1, waistY, nz))
                        || !isHeadPassable(instance.getBlock(nx, waistY, nz + 1))
                        || !isHeadPassable(instance.getBlock(nx, waistY, nz - 1))) {
                    stepCost += 0.85;
                }

                int nyKey = quantizeYKey(nextSurf);
                double ng = cur.g + stepCost;
                long nKey = packCell(nx, nyKey, nz);
                Double prevG = bestG.get(nKey);
                if (prevG != null && ng >= prevG - 1e-6) {
                    continue;
                }
                bestG.put(nKey, ng);
                double nf = ng + heuristic(nx, nextSurf, nz, gx, gY, gz);
                open.add(new Node(nx, nyKey, nz, nextSurf, ng, nf, cur));
            }
        }

        if (closest != startNode && (closest.x != sx || closest.z != sz)) {
            return smoothPath(instance, reconstructWaypoints(closest), regionManager);
        }
        return null;
    }

    private static List<Pos> reconstructWaypoints(Node end) {
        List<Pos> pts = new ArrayList<>();
        Node cur = end;
        while (cur != null && cur.parent != null) {
            pts.add(new Pos(cur.x + 0.5, cur.surfY, cur.z + 0.5));
            cur = cur.parent;
        }
        Collections.reverse(pts);
        return pts;
    }

    /**
     * String-pulling path smoother: replaces jagged grid zig-zags across open snow/plazas with
     * silky-smooth straight diagonal segments whenever the line between two waypoints is 100% clear.
     */
    private static List<Pos> smoothPath(InstanceContainer instance, List<Pos> raw, @Nullable LobbyRegionManager regions) {
        if (raw.size() <= 2) {
            return raw;
        }
        List<Pos> smoothed = new ArrayList<>();
        int anchor = 0;
        smoothed.add(raw.get(0));
        while (anchor < raw.size() - 1) {
            int furthest = anchor + 1;
            int maxLook = Math.min(raw.size() - 1, anchor + 8);
            for (int probe = maxLook; probe > anchor + 1; probe--) {
                if (hasFlatOrGentleLineOfSight(instance, raw.get(anchor), raw.get(probe), regions)) {
                    furthest = probe;
                    break;
                }
            }
            smoothed.add(raw.get(furthest));
            anchor = furthest;
        }
        return smoothed;
    }

    private static boolean hasFlatOrGentleLineOfSight(
            InstanceContainer instance, Pos a, Pos b, @Nullable LobbyRegionManager regions
    ) {
        double dx = b.x() - a.x();
        double dz = b.z() - a.z();
        double dist = Math.hypot(dx, dz);
        int steps = Math.max(2, (int) Math.ceil(dist / 0.45));
        double curY = a.y();
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double sx = a.x() + dx * t;
            double sz = a.z() + dz * t;
            Double ny = findWalkableSurfaceAt(instance, (int) Math.floor(sx), curY, (int) Math.floor(sz), regions);
            if (ny == null || Math.abs(ny - curY) > 0.55) {
                return false;
            }
            curY = ny;
        }
        return Math.abs(curY - b.y()) <= 0.65;
    }

    private @Nullable List<Pos> planLobbyExplorationPath(InstanceContainer instance, ThreadLocalRandom rng) {
        double maxR = config.wanderRadius;
        Pos bestCandidate = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int attempt = 0; attempt < 26; attempt++) {
            double angle = rng.nextDouble() * Math.PI * 2.0;
            double dist = 5.0 + rng.nextDouble() * Math.min(24.0, maxR * 0.78);
            double tx = currentPos.x() + Math.cos(angle) * dist;
            double tz = currentPos.z() + Math.sin(angle) * dist;

            double hdx = tx - homePos.x();
            double hdz = tz - homePos.z();
            if (hdx * hdx + hdz * hdz > maxR * maxR) {
                double homeAng = Math.atan2(homePos.z() - currentPos.z(), homePos.x() - currentPos.x())
                        + (rng.nextDouble() - 0.5) * 1.1;
                double d2 = 6.0 + rng.nextDouble() * Math.min(16.0, maxR * 0.5);
                tx = currentPos.x() + Math.cos(homeAng) * d2;
                tz = currentPos.z() + Math.sin(homeAng) * d2;
            }

            int bx = (int) Math.floor(tx);
            int bz = (int) Math.floor(tz);
            if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) continue;

            Pos snapped = snapToFloor(instance, new Pos(bx + 0.5, currentPos.y(), bz + 0.5));
            if (Math.abs(snapped.y() - currentPos.y()) > 9.0) continue;
            Double verify = findWalkableSurfaceAt(instance, snapped.blockX(), snapped.y(), snapped.blockZ());
            if (verify == null) continue;

            double score = rng.nextDouble() * 4.0;
            if (!recentSectorSet.contains(packSector(snapped))) {
                score += 12.0;
            }
            if (isSnowyOrIcy(instance, snapped)) {
                score += 2.5;
            }
            if (score > bestScore) {
                bestScore = score;
                bestCandidate = new Pos(bx + 0.5, verify, bz + 0.5);
            }
        }
        return bestCandidate != null ? findPathAStar(instance, currentPos, bestCandidate, 1.5) : null;
    }

    private @Nullable List<Pos> pickSnowSlideRun(InstanceContainer instance, Pos from, ThreadLocalRandom rng) {
        double maxR = config.wanderRadius;
        List<Pos> best = null;
        int bestLen = 0;

        for (int attempt = 0; attempt < 14; attempt++) {
            double angle = rng.nextDouble() * Math.PI * 2.0;
            double dirX = Math.cos(angle);
            double dirZ = Math.sin(angle);
            List<Pos> run = new ArrayList<>();
            double curY = from.y();
            for (int step = 1; step <= 12; step++) {
                double sx = from.x() + dirX * step;
                double sz = from.z() + dirZ * step;
                double hdx = sx - homePos.x();
                double hdz = sz - homePos.z();
                if (hdx * hdx + hdz * hdz > maxR * maxR) break;

                Double ny = findWalkableSurfaceAt(instance, (int) Math.floor(sx), curY, (int) Math.floor(sz));
                if (ny == null || (ny - curY) > 0.20 || (curY - ny) > 0.55) break;
                Pos pt = new Pos(sx, ny, sz);
                if (!isSnowyOrIcy(instance, pt)) break;
                run.add(pt);
                curY = ny;
            }
            if (run.size() >= 3 && run.size() > bestLen) {
                bestLen = run.size();
                best = run;
            }
        }
        return best;
    }

    private @Nullable Pos findNearbyInterestBlock(InstanceContainer instance, ThreadLocalRandom rng) {
        int rad = Math.min(20, Math.max(6, (int) Math.floor(config.wanderRadius * 0.6)));
        int cx = currentPos.blockX();
        int cy = currentPos.blockY();
        int cz = currentPos.blockZ();

        for (int attempt = 0; attempt < 48; attempt++) {
            int bx = cx + rng.nextInt(-rad, rad + 1);
            int bz = cz + rng.nextInt(-rad, rad + 1);
            if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) continue;
            for (int dy = -2; dy <= 4; dy++) {
                Block b = instance.getBlock(bx, cy + dy, bz);
                if (isInterestingLobbyBlock(b)) {
                    Pos candidate = new Pos(bx + 0.5, cy + dy, bz + 0.5);
                    if (candidate.distanceSquared(homePos) <= config.wanderRadius * config.wanderRadius) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    private static @Nullable Pos findStandableAdjacent(InstanceContainer instance, int bx, int by, int bz) {
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, -1}, {1, -1}, {-1, 1}};
        for (int[] off : offsets) {
            int tx = bx + off[0];
            int tz = bz + off[1];
            if (!instance.isChunkLoaded(tx >> 4, tz >> 4)) continue;
            for (int dy = 1; dy >= -4; dy--) {
                Double sy = getExactStandableSurfaceY(instance, tx, by + dy, tz);
                if (sy != null) {
                    return new Pos(tx + 0.5, sy, tz + 0.5);
                }
            }
        }
        return null;
    }

    private @Nullable Player findSocialVisitPlayer(InstanceContainer instance, ThreadLocalRandom rng) {
        List<Player> nearby = new ArrayList<>();
        double maxR2 = config.wanderRadius * config.wanderRadius;
        for (Player p : instance.getPlayers()) {
            if (!p.isOnline()) continue;
            Pos pp = p.getPosition();
            double d2 = pp.distanceSquared(currentPos);
            if (d2 >= 4.5 * 4.5 && d2 <= 24.0 * 24.0 && pp.distanceSquared(homePos) <= maxR2) {
                nearby.add(p);
            }
        }
        return nearby.isEmpty() ? null : nearby.get(rng.nextInt(nearby.size()));
    }

    private void markSectorVisited(Pos pos) {
        long sec = packSector(pos);
        if (recentSectorSet.add(sec)) {
            recentSectors.addLast(sec);
            while (recentSectors.size() > RECENT_SECTOR_MEMORY) {
                Long oldest = recentSectors.pollFirst();
                if (oldest != null) {
                    recentSectorSet.remove(oldest);
                }
            }
        }
    }

    private static long packSector(Pos pos) {
        int sx = Math.floorDiv(pos.blockX(), 6);
        int sz = Math.floorDiv(pos.blockZ(), 6);
        return (((long) sx) << 32) ^ (sz & 0xFFFFFFFFL);
    }

    private static int quantizeYKey(double surfY) {
        return (int) Math.round(surfY * 2.0); // 0.5-block vertical resolution distinguishes slabs/stairs cleanly!
    }

    private static long packCell(int bx, int yKey, int bz) {
        return (((long) bx & 0x3FFFFFFL) << 38) | (((long) bz & 0x3FFFFFFL) << 12) | (yKey & 0xFFFL);
    }

    private static double heuristic(int x, double y, int z, int gx, double gy, int gz) {
        int dx = Math.abs(x - gx);
        int dz = Math.abs(z - gz);
        return Math.max(dx, dz) + 0.414 * Math.min(dx, dz) + Math.abs(y - gy) * 1.15;
    }

    // ==================== Exact Minecraft Walkable Block Geometry ====================

    /**
     * Returns the walkable surface top height inside a block in {@code (0.0 .. 1.0]},
     * or {@code -1.0} if the block is air, passable decor, a hazard, or unwalkable (fences/walls/doors).
     */
    private static double getWalkableBlockTopHeight(Block block) {
        if (block.air() || block.liquid() || isHazardBlock(block)) {
            return -1.0;
        }
        String key = block.key().value();
        // NOTE: Never use key.contains("grass") (matches grass_block!) or key.contains("lantern") (matches sea_lantern!)
        if (key.contains("fence") || key.endsWith("_wall") || key.contains("iron_bars")
                || key.contains("glass_pane") || key.endsWith("_door")
                || key.contains("sign") || isTorchKey(key)
                || key.equals("lantern") || key.equals("soul_lantern")
                || key.contains("banner") || key.endsWith("_button") || key.equals("lever")
                || key.endsWith("rail") || isSmallPlantKey(key) || key.endsWith("candle")) {
            return -1.0;
        }
        if (key.endsWith("_trapdoor")) {
            if ("true".equals(block.getProperty("open"))) {
                return -1.0;
            }
            return "top".equals(block.getProperty("half")) ? 1.0 : 0.1875;
        }
        if (key.equals("snow")) {
            int layers = parseSnowLayers(block);
            return layers == 1 ? 0.0625 : (layers - 1) * 0.125;
        }
        if (key.contains("carpet")) {
            return 0.0625;
        }
        if (key.endsWith("_slab")) {
            return "bottom".equals(block.getProperty("type")) ? 0.5 : 1.0;
        }
        if (key.endsWith("_stairs")) {
            return "top".equals(block.getProperty("half")) ? 1.0 : 0.75;
        }
        if (key.equals("dirt_path") || key.equals("farmland")) {
            return 0.9375;
        }
        if (key.equals("mud") || key.equals("soul_sand")) {
            return 0.875;
        }
        return block.solid() ? 1.0 : -1.0;
    }

    private static boolean isTorchKey(String key) {
        return key.equals("torch") || key.equals("wall_torch")
                || key.equals("soul_torch") || key.equals("soul_wall_torch")
                || key.equals("redstone_torch") || key.equals("redstone_wall_torch");
    }

    private static boolean isSmallPlantKey(String key) {
        return key.equals("short_grass") || key.equals("tall_grass")
                || key.equals("short_dry_grass") || key.equals("tall_dry_grass")
                || key.equals("fern") || key.equals("large_fern")
                || key.equals("dead_bush") || key.equals("dandelion") || key.equals("poppy")
                || key.endsWith("_tulip") || key.endsWith("_orchid") || key.endsWith("_daisy")
                || key.endsWith("_bluet") || key.equals("cornflower") || key.equals("lily_of_the_valley")
                || key.equals("allium") || key.equals("rose_bush") || key.equals("peony")
                || key.equals("lilac") || key.equals("sunflower") || key.equals("pink_petals")
                || key.equals("wildflowers") || key.equals("leaf_litter")
                || key.endsWith("_sapling") || key.equals("vine") || key.equals("glow_lichen");
    }

    private static boolean isHazardBlock(Block block) {
        if (block.air()) return false;
        if (block.liquid()) return true;
        String key = block.key().value();
        if (key.equals("campfire") || key.equals("soul_campfire")) {
            return !"false".equals(block.getProperty("lit"));
        }
        return key.equals("fire") || key.equals("soul_fire") || key.equals("magma_block")
                || key.equals("cactus") || key.equals("sweet_berry_bush") || key.equals("powder_snow");
    }

    /**
     * True if Rem's upper body/head can safely occupy this block space (NEVER true for solid floor blocks!).
     */
    private static boolean isHeadPassable(Block block) {
        return isHeadPassable(block, 0, 0, 0, null);
    }

    private static boolean isHeadPassable(
            Block block, int bx, int by, int bz, @Nullable LobbyRegionManager regions
    ) {
        if (block.air()) return true;
        if (block.liquid() || isHazardBlock(block)) return false;
        String key = block.key().value();
        if (key.endsWith("_door")) {
            if ("true".equals(block.getProperty("open"))) {
                return true;
            }
            return isPlayerInteractableDoor(block, bx, by, bz, regions);
        }
        if (key.endsWith("_fence_gate")) {
            return "true".equals(block.getProperty("open"));
        }
        if (key.contains("fence") || key.endsWith("_wall") || key.contains("iron_bars")
                || key.contains("glass_pane") || key.endsWith("_trapdoor")) {
            return false;
        }
        if (key.equals("snow")) {
            return parseSnowLayers(block) <= 3;
        }
        if (key.contains("carpet") || key.contains("sign") || isTorchKey(key)
                || key.contains("banner") || key.endsWith("_button") || key.equals("lever")
                || key.endsWith("rail") || isSmallPlantKey(key) || key.contains("pressure_plate")) {
            return true;
        }
        return !block.solid();
    }

    /**
     * Checks if standing on block {@code (bx, supportY, bz)} yields a valid walkable surface
     * with clear 2-block headroom above it (correctly supporting grass_block, dirt_path, stairs,
     * slabs, closed trapdoors, carpets, snow layers, and player-interactable doors!).
     */
    private static @Nullable Double getExactStandableSurfaceY(InstanceContainer instance, int bx, int supportY, int bz) {
        return getExactStandableSurfaceY(instance, bx, supportY, bz, null);
    }

    private static @Nullable Double getExactStandableSurfaceY(
            InstanceContainer instance, int bx, int supportY, int bz, @Nullable LobbyRegionManager regions
    ) {
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) return null;
        Block support = instance.getBlock(bx, supportY, bz);
        double topH = getWalkableBlockTopHeight(support);
        if (topH <= 0.0) {
            return null;
        }
        double surfY = supportY + topH;
        // Thin snow/carpet overlays require a solid walkable block underneath
        String sKey = support.key().value();
        if ((sKey.equals("snow") || sKey.contains("carpet"))
                && getWalkableBlockTopHeight(instance.getBlock(bx, supportY - 1, bz)) <= 0.0) {
            return null;
        }
        // Check 2-block vertical body clearance strictly above surfY
        int footCheckY = (int) Math.floor(surfY + 0.05);
        if (footCheckY == supportY) {
            // Surface is inside supportY (e.g. bottom slab / snow layer / stair / dirt_path)
            if (!isHeadPassable(instance.getBlock(bx, supportY + 1, bz), bx, supportY + 1, bz, regions)
                    || !isHeadPassable(instance.getBlock(bx, supportY + 2, bz), bx, supportY + 2, bz, regions)) {
                return null;
            }
        } else {
            // Surface is at top of supportY (topH == 1.0)
            Block atFeet = instance.getBlock(bx, supportY + 1, bz);
            // If atFeet is itself a walkable overlay (snow/carpet/bottom-slab/stair), let supportY+1 claim it
            if (getWalkableBlockTopHeight(atFeet) > 0.0) {
                return null;
            }
            if (!isHeadPassable(atFeet, bx, supportY + 1, bz, regions)
                    || !isHeadPassable(instance.getBlock(bx, supportY + 2, bz), bx, supportY + 2, bz, regions)) {
                return null;
            }
        }
        return surfY;
    }

    /**
     * Verifies there is no solid floor/ceiling barrier vertically between {@code fromY} and {@code toY}
     * inside target column {@code (bx, bz)} so Rem can NEVER drop through a solid floor into a hollow room below!
     */
    private static boolean hasVerticalTransitionClearance(
            InstanceContainer instance, int bx, int bz, double fromY, double toY, @Nullable LobbyRegionManager regions
    ) {
        int loFootY = (int) Math.floor(Math.min(fromY, toY) + 0.05);
        int hiHeadY = (int) Math.floor(Math.max(fromY, toY) + 1.50);
        int supportBlockY = (int) Math.floor(toY - 0.05);
        for (int y = loFootY; y <= hiHeadY; y++) {
            if (y == supportBlockY) {
                continue; // target support block itself (e.g. bottom slab / dirt_path / snow layer)
            }
            if (!isHeadPassable(instance.getBlock(bx, y, bz), bx, y, bz, regions)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds the best walkable surface in column {@code (bx, bz)} reachable from {@code refY}
     * (step up <= 1.08 blocks, safe drop <= 2.25 blocks) with full vertical floor-occlusion checking.
     */
    private static @Nullable Double findWalkableSurfaceAt(InstanceContainer instance, int bx, double refY, int bz) {
        return findWalkableSurfaceAt(instance, bx, refY, bz, null);
    }

    private static @Nullable Double findWalkableSurfaceAt(
            InstanceContainer instance, int bx, double refY, int bz, @Nullable LobbyRegionManager regions
    ) {
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) return null;
        int baseSupportY = (int) Math.floor(refY - 0.05);
        Double bestY = null;
        double bestDiff = Double.POSITIVE_INFINITY;
        for (int dy = 2; dy >= -3; dy--) {
            Double surfY = getExactStandableSurfaceY(instance, bx, baseSupportY + dy, bz, regions);
            if (surfY == null) continue;
            double delta = surfY - refY;
            if (delta <= 1.08 && delta >= -2.25) {
                if (!hasVerticalTransitionClearance(instance, bx, bz, refY, surfY, regions)) {
                    continue;
                }
                double abs = Math.abs(delta);
                if (abs < bestDiff) {
                    bestDiff = abs;
                    bestY = surfY;
                }
            }
        }
        return bestY;
    }

    private static Pos snapToFloor(InstanceContainer instance, Pos pos) {
        int bx = pos.blockX();
        int bz = pos.blockZ();
        int baseSupportY = (int) Math.floor(pos.y() - 0.05);
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
            return pos;
        }
        int[] offsets = {0, 1, -1, 2, -2, 3, -3, 4, -4, 5, -5, -6, -7, -8, -9, -10, -11, -12};
        for (int dy : offsets) {
            Double surfY = getExactStandableSurfaceY(instance, bx, baseSupportY + dy, bz);
            if (surfY != null) {
                return new Pos(pos.x(), surfY, pos.z(), pos.yaw(), 0f);
            }
        }
        return pos;
    }

    private static int parseSnowLayers(Block snowBlock) {
        String layersProp = snowBlock.getProperty("layers");
        if (layersProp != null) {
            try {
                return Math.max(1, Math.min(8, Integer.parseInt(layersProp)));
            } catch (NumberFormatException ignored) {
            }
        }
        return 1;
    }

    private static boolean isInterestingLobbyBlock(Block block) {
        if (block.air()) return false;
        if (warmthScore(block) > 0) return true;
        String key = block.key().value();
        return key.contains("sign") || key.equals("jukebox") || key.equals("note_block")
                || key.equals("carved_pumpkin") || key.contains("flower")
                || key.contains("barrel") || key.contains("lectern");
    }

    private static boolean isSnowyOrIcy(InstanceContainer instance, Pos pos) {
        int bx = pos.blockX();
        int by = (int) Math.floor(pos.y() + 0.05);
        int bz = pos.blockZ();
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) return false;
        String atFoot = instance.getBlock(bx, by, bz).key().value();
        String below = instance.getBlock(bx, by - 1, bz).key().value();
        return atFoot.contains("snow") || below.contains("snow") || below.contains("ice");
    }

    private void syncHitboxInstance(InstanceContainer instance) {
        if (!config.enabled) {
            return;
        }
        if (hitboxEntity == null || hitboxEntity.isRemoved()) {
            Entity entity = new Entity(EntityType.INTERACTION);
            entity.setNoGravity(true);
            entity.setHasPhysics(false);
            entity.setSynchronizationTicks(Long.MAX_VALUE);
            if (entity.getEntityMeta() instanceof InteractionMeta meta) {
                meta.setWidth(0.9f * config.scale);
                meta.setHeight(1.6f * config.scale);
                meta.setResponse(true);
            }
            hitboxEntity = entity;
        }
        hitboxEntity.setInstance(instance, currentPos);
    }

    private void removeHitbox() {
        if (hitboxEntity != null) {
            if (!hitboxEntity.isRemoved()) {
                hitboxEntity.remove();
            }
            hitboxEntity = null;
        }
    }

    private static @Nullable Player findNearestPlayer(InstanceContainer instance, Pos from, double maxDist) {
        double bestSq = maxDist * maxDist;
        Player best = null;
        for (Player p : instance.getPlayers()) {
            if (!p.isOnline()) continue;
            double d2 = p.getPosition().distanceSquared(from);
            if (d2 < bestSq) {
                bestSq = d2;
                best = p;
            }
        }
        return best;
    }

    private static @Nullable Player findPlayerByUuid(InstanceContainer instance, UUID uuid) {
        for (Player p : instance.getPlayers()) {
            if (p.getUuid().equals(uuid)) {
                return p;
            }
        }
        return null;
    }

    private static float wrapAngleDiff(float currentDeg, float targetDeg) {
        float diff = (targetDeg - currentDeg) % 360.0f;
        if (diff > 180.0f) diff -= 360.0f;
        if (diff < -180.0f) diff += 360.0f;
        return diff;
    }

    private static float approachAngle(float currentDeg, float targetDeg, float maxStepDeg) {
        float diff = wrapAngleDiff(currentDeg, targetDeg);
        if (Math.abs(diff) <= maxStepDeg) {
            return targetDeg;
        }
        return currentDeg + Math.copySign(maxStepDeg, diff);
    }
}
