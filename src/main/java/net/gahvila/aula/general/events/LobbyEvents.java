package net.gahvila.aula.general.events;

import net.gahvila.aula.config.AulaConfig;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.core.AulaPermissions;
import net.gahvila.aula.general.effects.SeasonalMapManager;
import net.gahvila.aula.hotbar.HotbarManager;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.rem.RemLobbyManager;
import net.gahvila.aula.world.LobbyRegionManager;
import net.gahvila.aula.world.WorldEntityLoader;
import net.gahvila.gahvilacore.actionbar.ActionBarPriority;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.gahvilacore.minestom.actionbar.MinestomActionBarManager;
import net.kyori.adventure.sound.Sound;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerHand;
import net.minestom.server.entity.attribute.Attribute;
import net.minestom.server.entity.damage.Damage;
import net.minestom.server.entity.damage.DamageType;
import net.minestom.server.entity.metadata.other.ArmorStandMeta;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.entity.EntityAttackEvent;
import net.minestom.server.event.entity.EntityDamageEvent;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.event.player.PlayerBlockBreakEvent;
import net.minestom.server.event.player.PlayerBlockInteractEvent;
import net.minestom.server.event.player.PlayerBlockPlaceEvent;
import net.minestom.server.event.player.PlayerDeathEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerHandAnimationEvent;
import net.minestom.server.event.player.PlayerMoveEvent;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.client.play.ClientInputPacket;
import net.minestom.server.network.packet.server.play.BlockChangePacket;
import net.minestom.server.network.packet.server.play.EntityAnimationPacket;
import net.minestom.server.property.ServerProperties;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.tag.Tag;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Lobby join/spawn setup, world map-art sync, zero-damage vanilla-feel PvP, region protections
 * (hub boundary, spawn invisibility, interactive doors, sauna bench / stair sitting), and entity protection.
 */
public final class LobbyEvents {

    private static final long PVP_HURT_COOLDOWN_MS = 500L;
    private static final long DENY_MSG_COOLDOWN_MS = 1000L;
    private static final Tag<Byte> SEAT_ENTITY = Tag.Byte("aula:seat_entity");

    private static final Set<String> INTERACTIVE_BLOCK_NAMES = Set.of(
            "chest", "trapped_chest", "ender_chest", "barrel", "furnace", "blast_furnace", "smoker",
            "crafting_table", "cartography_table", "smithing_table", "loom", "grindstone", "stonecutter",
            "enchanting_table", "anvil", "chipped_anvil", "damaged_anvil", "brewing_stand", "beacon",
            "hopper", "dropper", "dispenser", "crafter", "lectern", "bell", "jukebox", "note_block",
            "lever", "repeater", "comparator", "daylight_detector", "campfire", "soul_campfire",
            "chiseled_bookshelf", "decorated_pot", "composter", "dragon_egg", "cake"
    );

    private final SeasonalMapManager seasonalMapManager;
    private final LobbyRegionManager regionManager;
    private final AulaPermissions permissions;
    private final HotbarManager hotbarManager;
    private final KokkikerhoManager kokkikerhoManager;
    private final AulaConfig config;
    private final @Nullable RemLobbyManager remLobbyManager;

    private final Map<UUID, Long> pvpLastHitMs = new ConcurrentHashMap<>();
    private final Map<UUID, long[]> swingTimestampsMs = new ConcurrentHashMap<>();
    private final Map<UUID, MotionSample> playerMotion = new ConcurrentHashMap<>();
    private final Map<UUID, Long> denyMessageCooldownMs = new ConcurrentHashMap<>();
    private final Map<UUID, Entity> activeSeats = new ConcurrentHashMap<>();

    private record MotionSample(Vec delta, boolean onGround, long timestampMs) {
    }

    public LobbyEvents(
            SeasonalMapManager seasonalMapManager,
            LobbyRegionManager regionManager,
            AulaPermissions permissions,
            HotbarManager hotbarManager,
            KokkikerhoManager kokkikerhoManager,
            AulaConfig config,
            @Nullable RemLobbyManager remLobbyManager
    ) {
        this.seasonalMapManager = seasonalMapManager;
        this.regionManager = regionManager;
        this.permissions = permissions;
        this.hotbarManager = hotbarManager;
        this.kokkikerhoManager = kokkikerhoManager;
        this.config = config;
        this.remLobbyManager = remLobbyManager;
    }

    public void register(EventNode<Event> events) {
        // Runs on Aula's EventNode (priority 0), strictly BEFORE GahvilaCore's MinestomSpawnHandler (priority 500)
        // so spawningInstance is assigned first and MinestomSpawnHandler can apply spawn.yml without a (0,0,0) flash.
        events.addListener(AsyncPlayerConfigurationEvent.class, event -> {
            Player player = event.getPlayer();
            if (!player.isOnline()) {
                return;
            }
            event.setSpawningInstance(seasonalMapManager.getActiveInstance());
            player.setRespawnPoint(getSpawnPos());
        });

        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            dismountSeat(player, false);
            regionManager.syncRegionEffects(player, player.getPosition());

            // Send world item-frame map art on join and after seasonal dimension switches
            MinecraftServer.getSchedulerManager().buildTask(() -> {
                if (player.isOnline()) {
                    seasonalMapManager.sendActiveWorldMapsTo(player);
                }
            }).delay(TaskSchedule.tick(5)).schedule();

            if (!event.isFirstSpawn()) {
                return;
            }
            player.setGameMode(GameMode.ADVENTURE);
            player.setHealth(20f);
            player.setFood(20);
            player.setFoodSaturation(20f);

            MinecraftServer.getSchedulerManager().buildTask(() -> {
                if (player.isOnline()) {
                    player.sendMessage(AulaLang.mm(player,
                            """
                            Liity meidän salaseuroihin:
                            <#0A7AFF><b>Bluesky</b></#0A7AFF>: <u><hover:show_text:'Klikkaa avataksesi Bluesky'><click:open_url:'https://bsky.gahvila.net'>bsky.gahvila.net</click></hover></u>
                            <#FF0033><b>YouTube</b></#FF0033>: <u><hover:show_text:'Klikkaa avataksesi YouTube'><click:open_url:'https://yt.gahvila.net'>yt.gahvila.net</click></hover></u>
                            <#5865F2><b>Discord</b></#5865F2>: <u><hover:show_text:'Klikkaa avataksesi Discord'><click:open_url:'https://dc.gahvila.net'>dc.gahvila.net</click></hover></u>""",
                            """
                            Join our secret societies:
                            <#0A7AFF><b>Bluesky</b></#0A7AFF>: <u><hover:show_text:'Click to open Bluesky'><click:open_url:'https://bsky.gahvila.net'>bsky.gahvila.net</click></hover></u>
                            <#FF0033><b>YouTube</b></#FF0033>: <u><hover:show_text:'Click to open YouTube'><click:open_url:'https://yt.gahvila.net'>yt.gahvila.net</click></hover></u>
                            <#5865F2><b>Discord</b></#5865F2>: <u><hover:show_text:'Click to open Discord'><click:open_url:'https://dc.gahvila.net'>dc.gahvila.net</click></hover></u>"""));
                }
            }).delay(TaskSchedule.tick(60)).schedule();
        });

        // Region boundary enforcement (hub exit: deny) + region potion effects (spawn invisibility)
        events.addListener(PlayerMoveEvent.class, event -> {
            if (event.isCancelled()) {
                return;
            }
            Player player = event.getPlayer();
            Pos from = player.getPosition();
            Pos to = event.getNewPosition();

            boolean bypass = canBypassProtection(player);
            if (!bypass) {
                LobbyRegionManager.Region boundary = regionManager.findViolatedExitBoundary(from, to);
                if (boundary != null) {
                    if (to.y() < boundary.min.y) {
                        event.setNewPosition(getSpawnPos());
                    } else {
                        event.setNewPosition(LobbyRegionManager.clampInside(to, boundary));
                    }
                    sendDenyMessage(player, boundary.flags.denyMessage);
                }
            }

            Pos effective = event.getNewPosition();
            // Track client per-tick movement delta so vanilla knockback preserves running/jumping momentum
            double dx = effective.x() - from.x();
            double dy = effective.y() - from.y();
            double dz = effective.z() - from.z();
            if (dx * dx + dy * dy + dz * dz < 9.0) { // ignore teleports
                playerMotion.put(player.getUuid(), new MotionSample(
                        new Vec(dx, dy, dz), event.isOnGround(), System.currentTimeMillis()));
            }
            if (from.blockX() != effective.blockX()
                    || from.blockY() != effective.blockY()
                    || from.blockZ() != effective.blockZ()) {
                regionManager.syncRegionEffects(player, effective);
            }
        });

        // Track hand swings so the 1.9+/26.3 vanilla attack cooldown matches the client indicator
        events.addListener(PlayerHandAnimationEvent.class, event -> {
            if (event.getHand() == PlayerHand.MAIN) {
                recordSwing(event.getPlayer().getUuid(), System.currentTimeMillis());
            }
        });

        // Periodic sync so teleports (e.g. /spawn or server selector) also update spawn invisibility promptly
        MinecraftServer.getSchedulerManager().buildTask(() -> {
            for (Player player : MinecraftServer.getConnectionManager().getOnlinePlayers()) {
                regionManager.syncRegionEffects(player, player.getPosition());
            }
        }).repeat(TaskSchedule.tick(10)).schedule();

        // Zero-damage lobby PvP (matching Paper lobby: knockback, red hurt flash, sounds, 0 actual HP loss)
        events.addListener(EntityAttackEvent.class, this::onEntityAttack);

        events.addListener(EntityDamageEvent.class, event -> {
            if (event.getEntity() instanceof Player player) {
                // Allow zero-damage PLAYER_ATTACK through so Minestom sends DamageEventPacket (red flash + tilt + sound)
                if (event.getDamage().getType().equals(DamageType.PLAYER_ATTACK)
                        && event.getDamage().getAmount() <= 0.0f) {
                    MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                        if (player.isOnline()) {
                            player.setHealth(20f);
                        }
                    });
                    return;
                }
                event.setCancelled(true);
                player.setHealth(20f);
                player.setFood(20);
                player.setFoodSaturation(20f);
            } else if (event.getEntity().hasTag(WorldEntityLoader.WORLD_ENTITY)
                    || event.getEntity().hasTag(SEAT_ENTITY)) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerDeathEvent.class, event -> {
            event.setChatMessage(null);
            event.setDeathText(null);
            Player player = event.getPlayer();
            player.setHealth(20f);
            player.setFood(20);
        });

        // Block break / place protection outside admin creative/hotbar-off bypass
        events.addListener(PlayerBlockBreakEvent.class, event -> {
            Player player = event.getPlayer();
            if (!canBypassProtection(player)) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerBlockPlaceEvent.class, event -> {
            Player player = event.getPlayer();
            if (!canBypassProtection(player)) {
                event.setCancelled(true);
            }
        });

        // Interactive doors (interact1..interact10), sauna bench / stair sitting, and hub use: deny
        events.addListener(PlayerBlockInteractEvent.class, this::onBlockInteract);

        // Dismount from sauna bench / stair seat when pressing Shift
        events.addListener(PlayerPacketEvent.class, event -> {
            if (event.getPacket() instanceof ClientInputPacket input && input.shift()) {
                Player player = event.getPlayer();
                if (activeSeats.containsKey(player.getUuid())) {
                    MinecraftServer.getSchedulerManager().scheduleNextTick(() -> dismountSeat(player, true));
                }
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            Player player = event.getPlayer();
            UUID uuid = player.getUuid();
            dismountSeat(player, false);
            pvpLastHitMs.remove(uuid);
            swingTimestampsMs.remove(uuid);
            playerMotion.remove(uuid);
            denyMessageCooldownMs.remove(uuid);
            regionManager.clearPlayer(uuid);
        });
    }

    // --- Zero-Damage Vanilla-Feel Lobby PvP ---

    private void onEntityAttack(EntityAttackEvent event) {
        if (!(event.getEntity() instanceof Player attacker) || !(event.getTarget() instanceof Player victim)) {
            return;
        }
        if (attacker == victim || !victim.isOnline()) {
            return;
        }
        if (victim.getGameMode() == GameMode.SPECTATOR || victim.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        // Keep active Kokkikerho matches focused on cooking without accidental knocks
        if (kokkikerhoManager.isInMatch(attacker) || kokkikerhoManager.isInMatch(victim)) {
            return;
        }
        // Respect region PvP & invincibility flags (e.g. hub=allow, spawn=invincible)
        if (!regionManager.isPvpAllowed(attacker.getPosition())
                || !regionManager.isPvpAllowed(victim.getPosition())) {
            return;
        }

        // Vanilla reach check (~3.0 blocks + latency tolerance)
        Pos attackerPos = attacker.getPosition();
        Pos victimPos = victim.getPosition();
        if (attackerPos.distanceSquared(victimPos) > 4.6 * 4.6) {
            return;
        }

        long now = System.currentTimeMillis();

        // Compute vanilla 1.9+/26.3 attack cooldown charge (default attack speed 4.0 -> 250ms full recharge)
        double attackSpeed = Math.max(0.5, attacker.getAttributeValue(Attribute.ATTACK_SPEED));
        double fullChargeMs = 1000.0 / attackSpeed;
        long prevSwing = getPreviousSwingMs(attacker.getUuid(), now);
        double chargeFrac = Math.min(1.0, Math.max(0.0, (now - prevSwing) / fullChargeMs));
        double strengthScale = 0.2 + chargeFrac * chargeFrac * 0.8;
        boolean fullCharge = strengthScale > 0.9;
        recordSwing(attacker.getUuid(), now);

        Instance inst = victim.getInstance();

        // Standard 10-tick (500ms) hurt invulnerability window
        Long lastHit = pvpLastHitMs.get(victim.getUuid());
        if (lastHit != null && (now - lastHit) < PVP_HURT_COOLDOWN_MS) {
            if (inst != null) {
                inst.playSound(Sound.sound(SoundEvent.ENTITY_PLAYER_ATTACK_NODAMAGE, Sound.Source.PLAYER, 0.8f, 1.0f),
                        victimPos.x(), victimPos.y(), victimPos.z());
            }
            return;
        }
        pvpLastHitMs.put(victim.getUuid(), now);

        // Dismount seated player if punched
        if (activeSeats.containsKey(victim.getUuid())) {
            dismountSeat(victim, false);
        }

        // Detect vanilla sprint-knockback & critical hit (falling + non-sprinting + full charge)
        MotionSample attackerSample = recentMotionSample(attacker.getUuid(), now, attacker.isOnGround());
        boolean sprintKnockback = fullCharge && attacker.isSprinting();
        boolean attackerAirborne = !attacker.isOnGround() || !attackerSample.onGround();
        boolean criticalHit = fullCharge && !sprintKnockback
                && attackerAirborne && attackerSample.delta().y() < -0.02;

        // Trigger vanilla DamageEventPacket (red flash + directional camera tilt from attackerPos + hurt sound)
        // with 0 actual HP loss
        victim.damage(new Damage(DamageType.PLAYER_ATTACK, attacker, attacker, attackerPos, 0.0f));
        victim.setHealth(20f);

        // Authentic vanilla knockback math (in blocks/tick, converted to Minestom blocks/sec):
        // 1. Base knockback (0.4 strength radially away from attacker, preserving victim's live movement)
        MotionSample victimSample = recentMotionSample(victim.getUuid(), now, victim.isOnGround());
        Vec victimDelta = victimSample.delta();
        double radX = victimPos.x() - attackerPos.x();
        double radZ = victimPos.z() - attackerPos.z();
        double radLen = Math.hypot(radX, radZ);
        double dirX;
        double dirZ;
        if (radLen > 1.0e-4) {
            dirX = radX / radLen;
            dirZ = radZ / radLen;
        } else {
            double yawRad = Math.toRadians(attackerPos.yaw());
            dirX = -Math.sin(yawRad);
            dirZ = Math.cos(yawRad);
        }

        double vx = victimDelta.x() * 0.5 + dirX * 0.4;
        double vz = victimDelta.z() * 0.5 + dirZ * 0.4;
        double vy;
        if (victim.isOnGround() && victimSample.onGround()) {
            vy = Math.min(0.4, victimDelta.y() * 0.5 + 0.4);
        } else {
            // Preserve upward jump momentum instead of Minestom's takeKnockback zeroing Y to 0.0!
            vy = Math.min(0.4, Math.max(victimDelta.y(), 0.22));
        }

        // 2. Vanilla sprint-hit extra knockback bonus (Player.attack push along attacker look + 0.1 lift)
        if (sprintKnockback) {
            double yawRad = Math.toRadians(attackerPos.yaw());
            vx += -Math.sin(yawRad) * 0.5;
            vz += Math.cos(yawRad) * 0.5;
            vy = Math.min(0.44, vy + 0.1);
            attacker.setSprinting(false);
        }

        double tps = ServerProperties.SERVER_TICKS_PER_SECOND.get();
        victim.setVelocity(new Vec(vx * tps, vy * tps, vz * tps));
        playerMotion.put(victim.getUuid(), new MotionSample(new Vec(vx, vy, vz), false, now));

        if (inst != null) {
            SoundEvent hitSound;
            if (sprintKnockback) {
                hitSound = SoundEvent.ENTITY_PLAYER_ATTACK_KNOCKBACK;
            } else if (criticalHit) {
                hitSound = SoundEvent.ENTITY_PLAYER_ATTACK_CRIT;
            } else if (fullCharge) {
                hitSound = SoundEvent.ENTITY_PLAYER_ATTACK_STRONG;
            } else {
                hitSound = SoundEvent.ENTITY_PLAYER_ATTACK_WEAK;
            }
            inst.playSound(Sound.sound(hitSound, Sound.Source.PLAYER, 0.9f, 1.0f),
                    victimPos.x(), victimPos.y(), victimPos.z());

            if (criticalHit) {
                victim.sendPacketToViewersAndSelf(new EntityAnimationPacket(
                        victim.getEntityId(),
                        EntityAnimationPacket.Animation.CRITICAL_EFFECT
                ));
            }
        }
        if (remLobbyManager != null) {
            remLobbyManager.onNearbyPlayerPvp(attacker, victim);
        }
    }

    private void recordSwing(UUID uuid, long nowMs) {
        swingTimestampsMs.compute(uuid, (k, arr) -> {
            if (arr == null) {
                return new long[]{nowMs, 0L};
            }
            // Ignore duplicate swing timestamp within the same tick (~35ms)
            if ((nowMs - arr[0]) < 35L) {
                return arr;
            }
            return new long[]{nowMs, arr[0]};
        });
    }

    private long getPreviousSwingMs(UUID uuid, long nowMs) {
        long[] arr = swingTimestampsMs.get(uuid);
        if (arr == null) {
            return 0L;
        }
        // If PlayerHandAnimationEvent arrived in the same tick right before EntityAttackEvent, use prior swing
        return (nowMs - arr[0]) < 35L ? arr[1] : arr[0];
    }

    private MotionSample recentMotionSample(UUID uuid, long nowMs, boolean fallbackOnGround) {
        MotionSample sample = playerMotion.get(uuid);
        if (sample == null || (nowMs - sample.timestampMs()) > 150L) {
            return new MotionSample(Vec.ZERO, fallbackOnGround, nowMs);
        }
        return sample;
    }

    // --- Interactive Doors, Sauna Bench Sitting, & Region Use Protection ---

    private void onBlockInteract(PlayerBlockInteractEvent event) {
        if (event.isCancelled() || event.getHand() != PlayerHand.MAIN) {
            return;
        }

        Player player = event.getPlayer();
        Instance instance = player.getInstance();
        if (instance == null) {
            return;
        }

        Point pos = event.getBlockPosition();
        Block block = event.getBlock();
        String key = block.key().value();

        // 0. Vanilla Creative / bypass light-block level cycling (0..15) when right-clicking with minecraft:light
        if (block.compare(Block.LIGHT)
                && canBypassProtection(player)
                && !player.isSneaking()
                && player.getItemInMainHand().material() == Material.LIGHT) {
            int currentLevel = 15;
            String levelProp = block.getProperty("level");
            if (levelProp != null) {
                try {
                    currentLevel = Integer.parseInt(levelProp);
                } catch (NumberFormatException ignored) {
                }
            }
            int nextLevel = (currentLevel + 1) & 15;
            instance.setBlock(pos, block.withProperty("level", Integer.toString(nextLevel)));
            event.setCancelled(true);
            event.setBlockingItemUse(true);
            sendLobbyActionBar(player, "lobby:light", ActionBarPriority.LOW,
                    AulaLang.mm(player,
                            "<yellow>Valotaso:</yellow> <white>" + nextLevel + "</white><gray>/15</gray>",
                            "<yellow>Light level:</yellow> <white>" + nextLevel + "</white><gray>/15</gray>"));
            return;
        }

        // 1. Toggleable doors, fence gates, and trapdoors
        if (isToggleableDoor(key) || key.endsWith("_fence_gate") || isToggleableTrapdoor(key)) {
            // Match vanilla client prediction: sneaking while holding any item skips block use
            if (player.isSneaking()
                    && (!player.getItemInMainHand().isAir() || !player.getItemInOffHand().isAir())) {
                return;
            }
            boolean allowed = canBypassProtection(player)
                    || regionManager.isUseOrInteractAllowed(pos);
            if (!allowed) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                // Revert the client's predicted open/close toggle (including the matching half of 2-block doors)
                resyncDoorLikeBlock(player, instance, pos, block, key);
                sendDenyMessage(player, regionManager.getDenyMessage(pos));
                return;
            }
            event.setCancelled(true);
            event.setBlockingItemUse(true);
            boolean nextOpen = toggleDoorLikeBlock(player, instance, pos, block, key);
            if (remLobbyManager != null && isToggleableDoor(key)) {
                remLobbyManager.onNearbyDoorToggled(player, pos, nextOpen);
            }
            return;
        }

        // 2. Sitting on sauna bench (unlit campfire in saunapenkki); stair/slab/carpet sitting is handled by
        //    GahvilaCore's MinestomPoseManager when present (with stair fallback only if PoseManager is disabled)
        if (!kokkikerhoManager.isInMatch(player) && !player.isSneaking() && regionManager.isSitAllowed(pos)) {
            boolean isSaunaBenchCampfire = (key.equals("campfire") || key.equals("soul_campfire"))
                    && "false".equals(block.getProperty("lit"))
                    && regionManager.isInteractAllowed(pos);
            GahvilaCoreMinestom coreRef = GahvilaCoreMinestom.getInstance();
            boolean poseManagerActive = coreRef != null && coreRef.getPoseManager() != null;
            boolean isBottomStair = !poseManagerActive
                    && key.endsWith("_stairs") && "bottom".equals(block.getProperty("half"));

            if (isSaunaBenchCampfire || isBottomStair) {
                if (trySitOnBlock(player, instance, pos, block, isSaunaBenchCampfire ? 0.44 : 0.50)) {
                    event.setCancelled(true);
                    event.setBlockingItemUse(true);
                    return;
                }
            }
        }

        // 3. Enforce hub use: deny on other interactive blocks
        if (!canBypassProtection(player) && !kokkikerhoManager.isInMatch(player) && isProtectedInteractiveBlock(key)) {
            if (!regionManager.isUseAllowed(pos)) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                sendDenyMessage(player, regionManager.getDenyMessage(pos));
            }
        }
    }

    private static void resyncDoorLikeBlock(Player player, Instance instance, Point pos, Block block, String key) {
        player.sendPacket(new BlockChangePacket(pos, block));
        if (key.endsWith("_door")) {
            String half = block.getProperty("half");
            int otherY = "upper".equals(half) ? pos.blockY() - 1 : pos.blockY() + 1;
            Point otherPos = pos.withY(otherY);
            Block other = instance.getBlock(otherPos);
            if (other.key().equals(block.key())) {
                player.sendPacket(new BlockChangePacket(otherPos, other));
            }
        }
    }

    private static boolean toggleDoorLikeBlock(Player actor, Instance instance, Point pos, Block block, String key) {
        boolean currentlyOpen = "true".equals(block.getProperty("open"));
        String nextOpen = currentlyOpen ? "false" : "true";
        Block updated = block.withProperty("open", nextOpen);
        instance.setBlock(pos, updated);

        // Doors are 2 blocks tall: keep the matching upper/lower half synced!
        if (key.endsWith("_door")) {
            String half = block.getProperty("half");
            int otherY = "upper".equals(half) ? pos.blockY() - 1 : pos.blockY() + 1;
            Block other = instance.getBlock(pos.blockX(), otherY, pos.blockZ());
            if (other.key().equals(block.key())) {
                instance.setBlock(pos.blockX(), otherY, pos.blockZ(), other.withProperty("open", nextOpen));
            }
        }

        // The clicking player's vanilla client already predicts & plays the door/trapdoor/gate toggle
        // sound locally at T=0ms; broadcast only to OTHER viewers (matching vanilla Level#playSound(except, ...))
        // with vanilla's randomized pitch [0.9, 1.0) so the actor never hears a delayed duplicate sound.
        SoundEvent sound = resolveToggleSound(key, !currentlyOpen);
        float pitch = 0.9f + ThreadLocalRandom.current().nextFloat() * 0.1f;
        Sound soundObj = Sound.sound(sound, Sound.Source.BLOCK, 1.0f, pitch);
        double sx = pos.blockX() + 0.5;
        double sy = pos.blockY() + 0.5;
        double sz = pos.blockZ() + 0.5;
        Chunk chunk = instance.getChunkAt(pos);
        if (chunk != null) {
            for (Player viewer : chunk.getViewers()) {
                if (viewer != actor) {
                    viewer.playSound(soundObj, sx, sy, sz);
                }
            }
        }
        return !currentlyOpen;
    }

    public static SoundEvent resolveToggleSound(String key, boolean opening) {
        if (key.endsWith("_fence_gate")) {
            if (key.contains("cherry")) {
                return opening ? SoundEvent.BLOCK_CHERRY_WOOD_FENCE_GATE_OPEN : SoundEvent.BLOCK_CHERRY_WOOD_FENCE_GATE_CLOSE;
            }
            if (key.contains("bamboo")) {
                return opening ? SoundEvent.BLOCK_BAMBOO_WOOD_FENCE_GATE_OPEN : SoundEvent.BLOCK_BAMBOO_WOOD_FENCE_GATE_CLOSE;
            }
            if (key.contains("crimson") || key.contains("warped")) {
                return opening ? SoundEvent.BLOCK_NETHER_WOOD_FENCE_GATE_OPEN : SoundEvent.BLOCK_NETHER_WOOD_FENCE_GATE_CLOSE;
            }
            return opening ? SoundEvent.BLOCK_FENCE_GATE_OPEN : SoundEvent.BLOCK_FENCE_GATE_CLOSE;
        }
        if (key.endsWith("_trapdoor")) {
            if (key.contains("copper")) {
                return opening ? SoundEvent.BLOCK_COPPER_TRAPDOOR_OPEN : SoundEvent.BLOCK_COPPER_TRAPDOOR_CLOSE;
            }
            if (key.contains("cherry")) {
                return opening ? SoundEvent.BLOCK_CHERRY_WOOD_TRAPDOOR_OPEN : SoundEvent.BLOCK_CHERRY_WOOD_TRAPDOOR_CLOSE;
            }
            if (key.contains("bamboo")) {
                return opening ? SoundEvent.BLOCK_BAMBOO_WOOD_TRAPDOOR_OPEN : SoundEvent.BLOCK_BAMBOO_WOOD_TRAPDOOR_CLOSE;
            }
            if (key.contains("crimson") || key.contains("warped")) {
                return opening ? SoundEvent.BLOCK_NETHER_WOOD_TRAPDOOR_OPEN : SoundEvent.BLOCK_NETHER_WOOD_TRAPDOOR_CLOSE;
            }
            return opening ? SoundEvent.BLOCK_WOODEN_TRAPDOOR_OPEN : SoundEvent.BLOCK_WOODEN_TRAPDOOR_CLOSE;
        }
        // Doors
        if (key.contains("copper")) {
            return opening ? SoundEvent.BLOCK_COPPER_DOOR_OPEN : SoundEvent.BLOCK_COPPER_DOOR_CLOSE;
        }
        if (key.contains("cherry")) {
            return opening ? SoundEvent.BLOCK_CHERRY_WOOD_DOOR_OPEN : SoundEvent.BLOCK_CHERRY_WOOD_DOOR_CLOSE;
        }
        if (key.contains("bamboo")) {
            return opening ? SoundEvent.BLOCK_BAMBOO_WOOD_DOOR_OPEN : SoundEvent.BLOCK_BAMBOO_WOOD_DOOR_CLOSE;
        }
        if (key.contains("crimson") || key.contains("warped")) {
            return opening ? SoundEvent.BLOCK_NETHER_WOOD_DOOR_OPEN : SoundEvent.BLOCK_NETHER_WOOD_DOOR_CLOSE;
        }
        return opening ? SoundEvent.BLOCK_WOODEN_DOOR_OPEN : SoundEvent.BLOCK_WOODEN_DOOR_CLOSE;
    }

    private boolean trySitOnBlock(Player player, Instance instance, Point pos, Block block, double yOffset) {
        // Require headroom above the seat block
        Block above = instance.getBlock(pos.blockX(), pos.blockY() + 1, pos.blockZ());
        if (above.solid()) {
            return false;
        }
        if (player.getPosition().distanceSquared(new Pos(pos.blockX() + 0.5, pos.blockY() + 0.5, pos.blockZ() + 0.5)) > 16.0) {
            return false;
        }

        dismountSeat(player, false);

        float seatYaw = facingToYaw(
                block.getProperty("facing"),
                block.key().value().endsWith("_stairs"),
                player.getPosition().yaw()
        );
        Pos seatPos = new Pos(pos.blockX() + 0.5, pos.blockY() + yOffset, pos.blockZ() + 0.5, seatYaw, 0f);

        Entity seat = new Entity(EntityType.ARMOR_STAND);
        seat.setNoGravity(true);
        seat.setHasPhysics(false);
        seat.setSynchronizationTicks(Long.MAX_VALUE);
        seat.setTag(SEAT_ENTITY, (byte) 1);
        ArmorStandMeta meta = (ArmorStandMeta) seat.getEntityMeta();
        meta.setInvisible(true);
        meta.setSilent(true);
        meta.setMarker(true);
        meta.setSmall(true);

        seat.setInstance(instance, seatPos).thenRun(() -> {
            if (player.isOnline() && player.getInstance() == instance && !seat.isRemoved()) {
                seat.addPassenger(player);
            } else if (!seat.isRemoved()) {
                seat.remove();
            }
        });
        activeSeats.put(player.getUuid(), seat);
        return true;
    }

    private void dismountSeat(Player player, boolean liftOnExit) {
        Entity seat = activeSeats.remove(player.getUuid());
        if (seat == null) {
            return;
        }
        Pos seatPos = seat.getPosition();
        if (seat.getPassengers().contains(player)) {
            seat.removePassenger(player);
        }
        if (!seat.isRemoved()) {
            seat.remove();
        }
        if (liftOnExit && player.isOnline()) {
            player.teleport(new Pos(
                    seatPos.x(),
                    Math.floor(seatPos.y()) + 1.05,
                    seatPos.z(),
                    player.getPosition().yaw(),
                    player.getPosition().pitch()
            ));
        }
    }

    // --- Helpers ---

    private boolean canBypassProtection(Player player) {
        if (kokkikerhoManager.isParticipating(player)) {
            return false;
        }
        return player.getGameMode() == GameMode.CREATIVE
                || ((permissions.isAdmin(player) || permissions.hasPermission(player, AulaPermissions.PERM_BYPASS))
                && !hotbarManager.getHotbarEnabled(player));
    }

    private Pos getSpawnPos() {
        GahvilaCoreMinestom core = GahvilaCoreMinestom.getInstance();
        if (core != null && core.getTeleportManager() != null) {
            var spawn = core.getTeleportManager().getSpawn();
            if (spawn != null && spawn.pos() != null) {
                return spawn.pos();
            }
        }
        return new Pos(
                config.spawnX,
                config.spawnY,
                config.spawnZ,
                config.spawnYaw,
                config.spawnPitch
        );
    }

    private void sendDenyMessage(Player player, @Nullable String denyMessage) {
        if (denyMessage == null || denyMessage.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = denyMessageCooldownMs.get(player.getUuid());
        if (last != null && (now - last) < DENY_MSG_COOLDOWN_MS) {
            return;
        }
        denyMessageCooldownMs.put(player.getUuid(), now);
        String localized = "Et voi tehdä tuota.".equals(denyMessage)
                ? AulaLang.pick(player, "Et voi tehdä tuota.", "You cannot do that.")
                : denyMessage;
        sendLobbyActionBar(player, "lobby:deny", ActionBarPriority.NORMAL, toMM("<red>" + localized + "</red>"));
    }

    private static void sendLobbyActionBar(Player player, String channelId, ActionBarPriority priority, net.kyori.adventure.text.Component component) {
        GahvilaCoreMinestom core = GahvilaCoreMinestom.getInstance();
        MinestomActionBarManager mgr = core != null ? core.getActionBarManager() : null;
        if (mgr != null) {
            mgr.show(player, channelId, priority, component, 2000L);
        } else {
            player.sendActionBar(component);
        }
    }

    public static boolean isToggleableDoor(String key) {
        return key.endsWith("_door") && !"iron_door".equals(key);
    }

    public static boolean isToggleableTrapdoor(String key) {
        return key.endsWith("_trapdoor") && !"iron_trapdoor".equals(key);
    }

    private static boolean isProtectedInteractiveBlock(String key) {
        return INTERACTIVE_BLOCK_NAMES.contains(key)
                || key.endsWith("_button")
                || key.endsWith("_bed")
                || key.endsWith("_shulker_box")
                || key.endsWith("_sign")
                || key.endsWith("_shelf")
                || key.endsWith("_candle")
                || key.endsWith("_candle_cake")
                || key.startsWith("potted_");
    }

    private static float facingToYaw(@Nullable String facing, boolean invertForBackrest, float fallbackYaw) {
        if (facing == null) return fallbackYaw;
        float yaw = switch (facing.toLowerCase()) {
            case "south" -> 0f;
            case "west" -> 90f;
            case "north" -> 180f;
            case "east" -> -90f;
            default -> fallbackYaw;
        };
        return invertForBackrest ? (yaw + 180f) % 360f : yaw;
    }
}
