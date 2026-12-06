package net.gahvila.aula.minigames.kokkikerho.station;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoRegistry;
import net.gahvila.gahvilacore.actionbar.ActionBarPriority;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoKeys;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoLoc;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.ProcessingRule;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.StationData;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.entity.metadata.display.TextDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.sound.SoundEvent;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Runtime state and floating Minestom Display entities for a single Kokkikerho cooking/cutting station.
 */
public class StationInstance {

    public enum Stage {
        EMPTY,
        PROCESSING,
        READY,
        BURNT
    }

    private final Instance world;
    private final StationData data;
    private final @Nullable KokkikerhoAchievementManager achievementManager;

    private Stage stage = Stage.EMPTY;
    private @Nullable ItemStack currentItem;
    private @Nullable String currentItemId;
    private @Nullable String currentState;
    private @Nullable ProcessingRule activeRule;
    private @Nullable UUID lastPlacedBy;

    private int elapsedTicks;
    private int cookTicks;
    private int burnTicks;
    private int chopsDone;
    private int requiredChops;

    private @Nullable Entity itemDisplay;
    private @Nullable Entity textDisplay;

    public StationInstance(Instance world, StationData data, @Nullable KokkikerhoAchievementManager achievementManager) {
        this.world = world;
        this.data = data;
        this.achievementManager = achievementManager;
    }

    public void setLastPlacedBy(@Nullable UUID lastPlacedBy) {
        this.lastPlacedBy = lastPlacedBy;
    }

    public StationData getData() {
        return data;
    }

    public KokkikerhoLoc getType() {
        return data.type;
    }

    public Stage getStage() {
        return stage;
    }

    public boolean isEmpty() {
        return stage == Stage.EMPTY;
    }

    public boolean isReadyOrBurnt() {
        return stage == Stage.READY || stage == Stage.BURNT;
    }

    public void startProcessing(
            ItemStack singleItem,
            String itemId,
            String state,
            ProcessingRule rule,
            KokkikerhoRegistry registry
    ) {
        clearDisplays();

        this.currentItem = singleItem.withAmount(1);
        this.currentItemId = itemId;
        this.currentState = state;
        this.activeRule = rule;
        this.elapsedTicks = 0;
        this.chopsDone = 0;

        double cookSec = rule.durationSeconds > 0 ? rule.durationSeconds : data.type.getDefaultCookSeconds();
        double burnSec = rule.burnAfterSeconds > 0 ? rule.burnAfterSeconds : data.type.getDefaultBurnSeconds();
        this.cookTicks = Math.max(10, (int) Math.round(cookSec * 20.0));
        this.burnTicks = Math.max(0, (int) Math.round(burnSec * 20.0));
        this.requiredChops = rule.requiredChops > 0 ? rule.requiredChops : data.type.getDefaultChops();
        this.stage = Stage.PROCESSING;

        spawnDisplays();
        updateDisplays(registry);
    }

    public void performChop(Player player, KokkikerhoRegistry registry) {
        if (stage != Stage.PROCESSING || !data.type.isCuttingBoard() || activeRule == null) {
            return;
        }
        chopsDone++;
        Pos effectLoc = data.location.toCenterPos(1.05);
        if (currentItem != null) {
            spawnParticle(Particle.ITEM.withItem(currentItem), effectLoc, 8, 0.15f, 0.1f, 0.15f, 0.05f);
            float pitch = Math.min(1.6f, 0.85f + (chopsDone * 0.12f));
            playSoundAt(effectLoc, SoundEvent.BLOCK_WOOD_HIT, 0.8f, pitch);
        }

        if (chopsDone >= requiredChops) {
            ItemStack output = registry.createIngredientItem(activeRule.outputItemId, activeRule.outputState);
            if (output != null) {
                this.currentItem = output;
                this.currentItemId = activeRule.outputItemId;
                this.currentState = activeRule.outputState;
            }
            this.stage = Stage.READY;
            updateItemDisplayStack();
            spawnParticle(Particle.HAPPY_VILLAGER, effectLoc, 8, 0.25f, 0.2f, 0.25f, 0.05f);
            playSoundAt(effectLoc, SoundEvent.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.25f);
            if (achievementManager != null) {
                achievementManager.recordChop(player);
            }
        } else {
            KokkikerhoSpeech.showActionBar(
                    player,
                    "kokkikerho:progress",
                    ActionBarPriority.NORMAL,
                    AulaLang.mm(player,
                            "<yellow>Pilkotaan: <white>" + chopsDone + "/" + requiredChops + "</white></yellow>",
                            "<yellow>Chopping: <white>" + chopsDone + "/" + requiredChops + "</white></yellow>"),
                    2000L
            );
        }

        updateDisplays(registry);
    }

    public void tick(int deltaTicks, KokkikerhoRegistry registry) {
        if (stage == Stage.EMPTY || !data.type.isTimed() || activeRule == null) {
            return;
        }
        elapsedTicks += deltaTicks;
        Pos effectLoc = data.location.toCenterPos(1.1);

        if (stage == Stage.PROCESSING) {
            spawnCookingEffects(effectLoc);
            if (elapsedTicks >= cookTicks) {
                ItemStack output = registry.createIngredientItem(activeRule.outputItemId, activeRule.outputState);
                if (output != null) {
                    this.currentItem = output;
                    this.currentItemId = activeRule.outputItemId;
                    this.currentState = activeRule.outputState;
                }
                this.stage = Stage.READY;
                this.elapsedTicks = 0;

                updateItemDisplayStack();
                spawnParticle(Particle.HAPPY_VILLAGER, effectLoc, 10, 0.25f, 0.2f, 0.25f, 0.05f);
                playSoundAt(effectLoc, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.9f, 1.4f);
            }
            updateDisplays(registry);
        } else if (stage == Stage.READY && burnTicks > 0) {
            if (elapsedTicks >= burnTicks) {
                this.currentItem = registry.createBurntItem();
                this.currentItemId = "palanut";
                this.currentState = "BURNT";
                this.stage = Stage.BURNT;
                this.elapsedTicks = 0;

                updateItemDisplayStack();
                spawnParticle(Particle.LARGE_SMOKE, effectLoc, 22, 0.25f, 0.25f, 0.25f, 0.04f);
                spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, effectLoc, 10, 0.2f, 0.3f, 0.2f, 0.03f);
                playSoundAt(effectLoc, SoundEvent.BLOCK_FIRE_EXTINGUISH, 0.9f, 0.9f);
                if (achievementManager != null && lastPlacedBy != null) {
                    Player placer = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(lastPlacedBy);
                    if (placer != null) {
                        achievementManager.recordBurn(placer);
                    }
                }
            } else if (elapsedTicks >= burnTicks / 2) {
                if ((elapsedTicks % 6) == 0) {
                    spawnParticle(Particle.LARGE_SMOKE, effectLoc, 4, 0.12f, 0.12f, 0.12f, 0.02f);
                    playSoundAt(effectLoc, SoundEvent.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
                }
            }
            updateDisplays(registry);
        } else if (stage == Stage.BURNT) {
            if ((elapsedTicks % 10) == 0) {
                spawnParticle(Particle.SMOKE, effectLoc, 3, 0.1f, 0.15f, 0.1f, 0.01f);
            }
        }
    }

    public @Nullable ItemStack takeItem() {
        if (stage == Stage.EMPTY || currentItem == null) {
            return null;
        }
        ItemStack result = currentItem;
        clear();
        return result;
    }

    public void clear() {
        this.stage = Stage.EMPTY;
        this.currentItem = null;
        this.currentItemId = null;
        this.currentState = null;
        this.activeRule = null;
        this.elapsedTicks = 0;
        this.cookTicks = 0;
        this.burnTicks = 0;
        this.chopsDone = 0;
        this.requiredChops = 0;
        clearDisplays();
    }

    private void spawnCookingEffects(Pos loc) {
        if ((elapsedTicks % 6) != 0) {
            return;
        }
        switch (data.type) {
            case NUOTIO -> {
                spawnParticle(Particle.FLAME, loc, 2, 0.15f, 0.08f, 0.15f, 0.01f);
                spawnParticle(Particle.SMOKE, loc, 3, 0.12f, 0.15f, 0.12f, 0.01f);
                if ((elapsedTicks % 18) == 0) {
                    playSoundAt(loc, SoundEvent.BLOCK_CAMPFIRE_CRACKLE, 0.7f, 1.1f);
                }
            }
            case KATTILA -> {
                spawnParticle(Particle.BUBBLE_POP, loc, 5, 0.15f, 0.08f, 0.15f, 0.02f);
                spawnParticle(Particle.CLOUD, loc, 2, 0.1f, 0.12f, 0.1f, 0.01f);
                if ((elapsedTicks % 18) == 0) {
                    playSoundAt(loc, SoundEvent.BLOCK_BUBBLE_COLUMN_UPWARDS_AMBIENT, 0.7f, 1.15f);
                }
            }
            case UUNI -> {
                spawnParticle(Particle.SMOKE, loc, 3, 0.15f, 0.1f, 0.15f, 0.01f);
                spawnParticle(Particle.SMALL_FLAME, loc, 2, 0.12f, 0.05f, 0.12f, 0.01f);
                if ((elapsedTicks % 18) == 0) {
                    playSoundAt(loc, SoundEvent.BLOCK_FURNACE_FIRE_CRACKLE, 0.7f, 1.0f);
                }
            }
            default -> {
            }
        }
    }

    private void spawnDisplays() {
        Block block = world.getBlock(data.location.toBlockPos());
        boolean isPressurePlate = block.key().value().endsWith("_pressure_plate");
        double itemOffsetY = isPressurePlate ? 0.30 : 1.18;
        double textOffsetY = isPressurePlate ? 0.68 : 1.56;

        Pos itemLoc = data.location.toCenterPos(itemOffsetY);
        Pos textLoc = data.location.toCenterPos(textOffsetY);

        Entity itemEnt = new Entity(EntityType.ITEM_DISPLAY);
        itemEnt.setNoGravity(true);
        itemEnt.setHasPhysics(false);
        itemEnt.setSynchronizationTicks(Long.MAX_VALUE);
        itemEnt.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        ItemDisplayMeta itemMeta = (ItemDisplayMeta) itemEnt.getEntityMeta();
        if (currentItem != null) {
            itemMeta.setItemStack(currentItem);
        }
        itemMeta.setDisplayContext(ItemDisplayMeta.DisplayContext.GROUND);
        itemMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        itemMeta.setScale(new Vec(0.55, 0.55, 0.55));
        itemEnt.setInstance(world, itemLoc);
        this.itemDisplay = itemEnt;

        Entity textEnt = new Entity(EntityType.TEXT_DISPLAY);
        textEnt.setNoGravity(true);
        textEnt.setHasPhysics(false);
        textEnt.setSynchronizationTicks(Long.MAX_VALUE);
        textEnt.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        TextDisplayMeta textMeta = (TextDisplayMeta) textEnt.getEntityMeta();
        textMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        textMeta.setAlignment(TextDisplayMeta.Alignment.CENTER);
        textMeta.setShadow(true);
        textMeta.setSeeThrough(true);
        textMeta.setViewRange(0.22f);
        textMeta.setLineWidth(140);
        textMeta.setBackgroundColor(argb(140, 20, 20, 20));
        textMeta.setScale(new Vec(0.55, 0.55, 0.55));
        textEnt.setInstance(world, textLoc);
        this.textDisplay = textEnt;
    }

    private void updateItemDisplayStack() {
        if (itemDisplay != null && !itemDisplay.isRemoved() && currentItem != null) {
            ItemDisplayMeta meta = (ItemDisplayMeta) itemDisplay.getEntityMeta();
            meta.setItemStack(currentItem);
        }
    }

    private void updateDisplays(KokkikerhoRegistry registry) {
        if (textDisplay == null || textDisplay.isRemoved()) {
            return;
        }
        String itemName = resolveCurrentPlainName(registry);
        String bar;
        String status;

        switch (stage) {
            case PROCESSING -> {
                double ratio = data.type.isCuttingBoard()
                        ? (requiredChops > 0 ? (double) chopsDone / requiredChops : 0.0)
                        : (cookTicks > 0 ? (double) elapsedTicks / cookTicks : 0.0);
                bar = buildProgressBar(ratio, "<gold>");
                status = data.type.getActiveActionLabel();
            }
            case READY -> {
                if (data.type.isTimed() && burnTicks > 0 && elapsedTicks >= burnTicks / 2) {
                    double burnRatio = (double) elapsedTicks / burnTicks;
                    bar = buildProgressBar(burnRatio, "<red>");
                    status = "<red><b>Palaa pian!</b></red>";
                } else {
                    bar = buildProgressBar(1.0, "<green>");
                    status = "<green><b>Valmis!</b></green>";
                }
            }
            case BURNT -> {
                bar = "<dark_gray>[██████]</dark_gray>";
                status = "<dark_gray><b>Palanut!</b></dark_gray>";
            }
            default -> {
                bar = "";
                status = "";
            }
        }

        Component component = toMM("<white>" + itemName + "</white>\n" + bar + " " + status);
        TextDisplayMeta meta = (TextDisplayMeta) textDisplay.getEntityMeta();
        meta.setText(component);
    }

    private String resolveCurrentPlainName(KokkikerhoRegistry registry) {
        if (stage == Stage.BURNT) {
            return "Palanut ruoka";
        }
        if (currentItemId != null && currentState != null) {
            var stateDef = registry.getStateDef(currentItemId, currentState);
            if (stateDef != null) {
                return registry.getPlainDisplayName(stateDef);
            }
        }
        return currentItem != null ? currentItem.material().key().value() : "";
    }

    private static String buildProgressBar(double ratio, String activeColor) {
        int total = 6;
        int filled = (int) Math.round(Math.max(0.0, Math.min(1.0, ratio)) * total);
        return "<gray>[</gray>" + activeColor + "█".repeat(filled)
                + "<dark_gray>" + "░".repeat(total - filled) + "<gray>]</gray>";
    }

    private void clearDisplays() {
        if (itemDisplay != null) {
            if (!itemDisplay.isRemoved()) itemDisplay.remove();
            itemDisplay = null;
        }
        if (textDisplay != null) {
            if (!textDisplay.isRemoved()) textDisplay.remove();
            textDisplay = null;
        }
    }

    private void spawnParticle(Particle particle, Pos loc, int count, float ox, float oy, float oz, float speed) {
        ParticlePacket packet = new ParticlePacket(particle, false, false, loc.x(), loc.y(), loc.z(), ox, oy, oz, speed, count);
        world.sendGroupedPacket(packet);
    }

    private void playSoundAt(Pos loc, SoundEvent sound, float volume, float pitch) {
        world.playSound(Sound.sound(sound, Sound.Source.BLOCK, volume, pitch), loc.x(), loc.y(), loc.z());
    }

    private static int argb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }
}
