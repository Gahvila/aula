package net.gahvila.aula.minigames.kokkikerho.audio;

import net.gahvila.gahvilacore.music.engine.model.Song;
import net.gahvila.gahvilacore.music.engine.player.AudioListener;
import net.gahvila.gahvilacore.music.engine.player.Playlist;
import net.gahvila.gahvilacore.music.engine.player.SoundCategory;
import net.gahvila.gahvilacore.music.engine.player.SoundLocation;
import net.gahvila.gahvilacore.music.teto.TetoSpeech;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.gahvilacore.minestom.music.MinestomGlobalSoundEmitter;
import net.gahvila.gahvilacore.minestom.music.MinestomMusicSyncManager;
import net.gahvila.gahvilacore.minestom.music.MinestomSongPlayer;
import net.gahvila.gahvilacore.minestom.music.MinestomStaticSoundEmitter;
import net.gahvila.gahvilacore.minestom.teto.MinestomTetoSpeech;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.entity.Player;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages NBS sound effects (printer SFX) and background music from config/aula/songs/
 * using GahvilaCore's NBS engine, MusicSyncManager external mute API, and Teto audio ducking.
 */
public class KokkikerhoMusicManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoMusicManager.class);
    private static final String PRINTER_SONG_BASE = "printer_sound_effect";
    private static final String PRINTER_SONG_FILE = PRINTER_SONG_BASE + ".nbs";
    private static final String MUTE_SOURCE = "kokkikerho";
    private static final int NORMAL_BGM_VOLUME = 55;

    private static final float NORMAL_LISTENER_VOLUME = 1.0f;
    private static final float DUCKED_LISTENER_VOLUME = 0.4f;

    private final @Nullable GahvilaCoreMinestom core;
    private final Path songsDir;

    private @Nullable Song printerSong;
    private final List<Song> backgroundSongs = new ArrayList<>();

    private @Nullable MinestomSongPlayer printerPlayer;
    private @Nullable MinestomSongPlayer bgmPlayer;
    private @Nullable Task duckingTask;
    private final Set<UUID> duckedPlayers = ConcurrentHashMap.newKeySet();
    private final Set<UUID> mutedListeners = ConcurrentHashMap.newKeySet();

    public KokkikerhoMusicManager(Path dataFolder, @Nullable GahvilaCoreMinestom core) {
        this.core = core;
        this.songsDir = dataFolder.resolve("songs");
        ensureSongsFolder();
        reloadSongs();
    }

    private void ensureSongsFolder() {
        try {
            Files.createDirectories(songsDir);
        } catch (IOException ex) {
            LOGGER.warn("[Kokkikerho] Failed preparing songs folder: {}", ex.getMessage());
        }
    }

    public void reloadSongs() {
        printerSong = null;
        backgroundSongs.clear();

        File printerFile = resolvePrinterSongFile();
        if (printerFile != null && printerFile.isFile()) {
            try {
                printerSong = Song.fromFile(printerFile);
            } catch (Exception ex) {
                LOGGER.warn("[Kokkikerho] Failed to decode {}: {}", printerFile.getName(), ex.getMessage());
            }
        }

        File[] files = songsDir.toFile().listFiles((dir, name) -> isSupportedSongFileName(name)
                && !isPrinterSongFileName(name));
        if (files != null) {
            Arrays.sort(files, Comparator
                    .comparingInt((File f) -> formatPriority(f.getName()))
                    .thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            Set<String> loadedBaseNames = new HashSet<>();
            for (File file : files) {
                String baseKey = stripSongExtension(file.getName()).toLowerCase(Locale.ROOT);
                if (!loadedBaseNames.add(baseKey)) {
                    continue;
                }
                try {
                    Song song = Song.fromFile(file);
                    if (song != null) {
                        backgroundSongs.add(song);
                    }
                } catch (Exception ex) {
                    LOGGER.warn("[Kokkikerho] Failed to decode BGM {}: {}", file.getName(), ex.getMessage());
                }
            }
        }

        LOGGER.info("[Kokkikerho] Loaded {} background song(s) from {} (printer SFX={})",
                backgroundSongs.size(), songsDir, printerSong != null);
    }

    private @Nullable File resolvePrinterSongFile() {
        for (String ext : List.of(".gmus", ".gmus.json", ".nbs", ".zip")) {
            File candidate = songsDir.resolve(PRINTER_SONG_BASE + ext).toFile();
            if (candidate.isFile()) {
                return candidate;
            }
        }
        return null;
    }

    public static boolean isSupportedSongFileName(@Nullable String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".gmus")
                || lower.endsWith(".gmus.json")
                || lower.endsWith(".nbs")
                || lower.endsWith(".zip");
    }

    private static boolean isPrinterSongFileName(String name) {
        return stripSongExtension(name).equalsIgnoreCase(PRINTER_SONG_BASE);
    }

    private static int formatPriority(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gmus")) return 0;
        if (lower.endsWith(".gmus.json")) return 1;
        if (lower.endsWith(".nbs")) return 2;
        if (lower.endsWith(".zip")) return 3;
        return 4;
    }

    private static String stripSongExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gmus.json")) return name.substring(0, name.length() - 10);
        if (lower.endsWith(".gmus")) return name.substring(0, name.length() - 5);
        if (lower.endsWith(".nbs")) return name.substring(0, name.length() - 4);
        if (lower.endsWith(".zip")) return name.substring(0, name.length() - 4);
        return name;
    }

    public long getPrinterDurationTicks() {
        if (printerSong == null) {
            return 0L;
        }
        return Math.max(40L, Math.round(printerSong.getSongLengthInSeconds() * 20.0));
    }

    public long getPrinterCurrentTick() {
        return printerPlayer != null ? printerPlayer.getTick() : -1L;
    }

    public long getPrinterLengthTicks() {
        return printerSong != null ? printerSong.getSongLength() : 0L;
    }

    public boolean playPrinterSound(String worldName, Point loc, Collection<UUID> matchPlayerIds) {
        stopPrinterSound();
        if (printerSong == null || loc == null) {
            return false;
        }
        MinestomStaticSoundEmitter emitter = new MinestomStaticSoundEmitter(
                new SoundLocation(worldName, loc.x(), loc.y(), loc.z()));
        MinestomSongPlayer.Builder builder = core != null ? core.createSongPlayer() : MinestomSongPlayer.builder();
        MinestomSongPlayer sp = builder
                .soundEmitter(emitter)
                .soundCategory(SoundCategory.BLOCKS)
                .volume(100)
                .build();
        addOnlineListeners(sp, matchPlayerIds);
        sp.playSong(printerSong);
        for (UUID id : matchPlayerIds) {
            setMusicBlockMuted(id, true);
        }
        this.printerPlayer = sp;
        return true;
    }

    public void startBackgroundMusic(Collection<UUID> matchPlayerIds) {
        stopBackgroundMusic();
        if (backgroundSongs.isEmpty()) {
            return;
        }
        List<Song> shuffled = new ArrayList<>(backgroundSongs);
        Collections.shuffle(shuffled);
        Playlist playlist = new Playlist(shuffled);
        MinestomSongPlayer.Builder builder = core != null ? core.createSongPlayer() : MinestomSongPlayer.builder();
        MinestomSongPlayer sp = builder
                .soundEmitter(new MinestomGlobalSoundEmitter())
                .soundCategory(SoundCategory.RECORDS)
                .volume(NORMAL_BGM_VOLUME)
                .queue(playlist)
                .build();
        sp.loopQueue(true);
        addOnlineListeners(sp, matchPlayerIds);
        sp.play();
        for (UUID id : matchPlayerIds) {
            setMusicBlockMuted(id, true);
        }
        this.bgmPlayer = sp;
        duckedPlayers.clear();
        ensureDuckingTask();
    }

    private static void addOnlineListeners(MinestomSongPlayer songPlayer, Collection<UUID> listenerIds) {
        if (listenerIds == null) {
            return;
        }
        for (UUID uuid : listenerIds) {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
            if (player != null && player.isOnline()) {
                songPlayer.addListener(player);
            }
        }
    }

    public void addListener(Player player) {
        if (player == null || !player.isOnline()) return;
        boolean added = false;
        if (printerPlayer != null && printerPlayer.isPlaying()) {
            printerPlayer.addListener(player);
            added = true;
        }
        if (bgmPlayer != null && bgmPlayer.isPlaying()) {
            bgmPlayer.addListener(player);
            added = true;
        }
        if (added) {
            setMusicBlockMuted(player.getUuid(), true);
        }
    }

    public void removeListener(UUID uuid) {
        if (printerPlayer != null) {
            printerPlayer.removeListener(uuid);
        }
        if (bgmPlayer != null) {
            bgmPlayer.removeListener(uuid);
        }
        duckedPlayers.remove(uuid);
        setMusicBlockMuted(uuid, false);
    }

    public void stopPrinterSound() {
        if (printerPlayer != null) {
            try {
                printerPlayer.stop();
            } catch (Throwable ignored) {
            }
            printerPlayer = null;
        }
        syncMutedListeners();
    }

    public void finishBackgroundMusicGracefully() {
        if (bgmPlayer == null) {
            return;
        }
        try {
            if (!bgmPlayer.isPlaying()) {
                stopBackgroundMusic();
                return;
            }
            bgmPlayer.loopQueue(false);
            bgmPlayer.getQueue().clearQueue();
            bgmPlayer.setSongEndListener(event -> MinecraftServer.getSchedulerManager().scheduleNextTick(this::stopBackgroundMusic));
        } catch (Throwable t) {
            stopBackgroundMusic();
        }
    }

    public void stopBackgroundMusic() {
        if (bgmPlayer != null) {
            try {
                bgmPlayer.stop();
            } catch (Throwable ignored) {
            }
            bgmPlayer = null;
        }
        duckedPlayers.clear();
        stopDuckingTask();
        syncMutedListeners();
    }

    public void stopAll() {
        stopPrinterSound();
        stopBackgroundMusic();
        for (UUID uuid : new ArrayList<>(mutedListeners)) {
            setMusicBlockMuted(uuid, false);
        }
    }

    private void ensureDuckingTask() {
        if (duckingTask != null && duckingTask.isAlive()) {
            return;
        }
        this.duckingTask = MinecraftServer.getSchedulerManager().buildTask(() -> {
            if (bgmPlayer == null || !bgmPlayer.isPlaying()) {
                stopDuckingTask();
                syncMutedListeners();
                return;
            }
            for (UUID uuid : List.copyOf(bgmPlayer.getListeners().keySet())) {
                MinestomTetoSpeech teto = core != null ? core.getTetoSpeech() : null;
                boolean speakingToPlayer = teto != null
                        ? teto.isSpeakingTo(uuid)
                        : (TetoSpeech.isAvailable() && TetoSpeech.isSpeakingTo(uuid));
                if (speakingToPlayer) {
                    if (duckedPlayers.add(uuid)) {
                        setBgmListenerVolume(uuid, DUCKED_LISTENER_VOLUME);
                    }
                } else {
                    if (duckedPlayers.remove(uuid)) {
                        setBgmListenerVolume(uuid, NORMAL_LISTENER_VOLUME);
                    }
                }
            }
        }).delay(TaskSchedule.tick(2)).repeat(TaskSchedule.tick(4)).schedule();
    }

    private void stopDuckingTask() {
        if (duckingTask != null) {
            duckingTask.cancel();
            duckingTask = null;
        }
        if (bgmPlayer != null) {
            for (UUID uuid : duckedPlayers) {
                setBgmListenerVolume(uuid, NORMAL_LISTENER_VOLUME);
            }
        }
        duckedPlayers.clear();
    }

    private void setBgmListenerVolume(UUID uuid, float volume) {
        if (bgmPlayer == null) {
            return;
        }
        AudioListener listener = bgmPlayer.getListeners().get(uuid);
        if (listener != null) {
            listener.setVolume(volume);
        }
    }

    private void syncMutedListeners() {
        for (UUID uuid : new ArrayList<>(mutedListeners)) {
            boolean listeningPrinter = printerPlayer != null && printerPlayer.isPlaying()
                    && printerPlayer.getListeners().containsKey(uuid);
            boolean listeningBgm = bgmPlayer != null && bgmPlayer.isPlaying()
                    && bgmPlayer.getListeners().containsKey(uuid);
            if (!listeningPrinter && !listeningBgm) {
                setMusicBlockMuted(uuid, false);
            }
        }
    }

    private void setMusicBlockMuted(UUID uuid, boolean muted) {
        if (muted) {
            mutedListeners.add(uuid);
        } else {
            mutedListeners.remove(uuid);
        }
        MinestomMusicSyncManager musicSync = core != null ? core.getMusicSyncManager() : null;
        if (musicSync != null) {
            musicSync.setExternalMusicMute(uuid, MUTE_SOURCE, muted);
        }
    }
}
