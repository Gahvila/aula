package net.gahvila.aula.boards;

import net.gahvila.aula.boards.BoardConfig.BackdropDef;
import net.gahvila.aula.boards.BoardConfig.CountSubDisplayDef;
import net.gahvila.aula.boards.BoardConfig.HoverHighlightDef;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.entity.MetadataHolder;
import net.minestom.server.entity.Player;
import net.minestom.server.network.packet.server.CachedPacket;
import net.minestom.server.network.packet.server.play.DestroyEntitiesPacket;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import net.minestom.server.utils.Direction;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight packet-only {@code TEXT_DISPLAY} overlays for Aula boards:
 * <ul>
 *   <li>{@link CountTextDisplay}: crisp 1-entity server player-count popups with 60–240 FPS slide + scale-pop + alpha fade.</li>
 *   <li>{@link BackdropDisplay}: translucent frosted-glass panel &amp; thin accent border behind transparent map boards.</li>
 *   <li>{@link HoverHighlightDisplay}: smooth 60–240 FPS gliding accent underline &amp; subtle color sheen over hovered buttons.</li>
 * </ul>
 *
 * <p>Uses dedicated virtual entity IDs ({@code 1_250_000_000+}) so overlays never collide with world
 * entities, virtual item frames ({@code 1_200_000_000+}), or Kokkikerho entities.</p>
 */
public final class VirtualTextDisplayOverlay {

    private static final AtomicInteger NEXT_ENTITY_ID = new AtomicInteger(1_250_000_000);
    private static final Component SPACE_COMPONENT = Component.text(" ");
    private static final byte BILLBOARD_FIXED = 0;
    private static final int FULL_BRIGHTNESS = (15 << 4) | (15 << 20);
    // BoardGeometry.boardCenter() sits 0.0625 (1/16) blocks out from the back wall (visible item frame depth),
    // whereas invisible GLOW_ITEM_FRAME maps sit ~0.0078 (1/128) blocks out from the back wall.
    // Offsetting relative to boardCenter by -0.0600 places backdrops at +0.0025 from the wall (5.3mm behind the map).
    private static final double BACKDROP_FILL_Z = -0.0600;
    private static final double BACKDROP_BORDER_Z = -0.0590;
    private static final double HOVER_BAR_Z = -0.0535;
    private static final double COUNT_TEXT_NORMAL_OFFSET = -0.0500;

    private VirtualTextDisplayOverlay() {
    }

    public static int parseArgb(@Nullable String hex, int fallback) {
        if (hex == null || hex.isBlank()) {
            return fallback;
        }
        String s = hex.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        } else if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        }
        try {
            if (s.length() == 6) {
                return 0xFF000000 | (int) Long.parseLong(s, 16);
            }
            if (s.length() == 8) {
                return (int) Long.parseLong(s, 16);
            }
        } catch (NumberFormatException ignored) {
        }
        return fallback;
    }

    public static int parseRgb(@Nullable String hex, int fallbackRgb) {
        return parseArgb(hex, 0xFF000000 | (fallbackRgb & 0xFFFFFF)) & 0xFFFFFF;
    }

    private static int scaleAlpha(int argb, double factor) {
        int baseA = (argb >>> 24) & 0xFF;
        int scaledA = (int) Math.round(baseA * Math.max(0.0, Math.min(1.0, factor)));
        return (scaledA << 24) | (argb & 0xFFFFFF);
    }

    private static byte toTextOpacityByte(double progress) {
        if (progress <= 0.0) {
            return 26;
        }
        if (progress >= 1.0) {
            return (byte) -1; // unsigned 255
        }
        int alpha = 26 + (int) Math.round(progress * (255 - 26));
        return (byte) Math.min(255, Math.max(26, alpha));
    }

    private static float facingYaw(Direction facing) {
        return switch (facing) {
            case SOUTH -> 0f;
            case WEST -> 90f;
            case NORTH -> 180f;
            case EAST -> -90f;
            default -> 0f;
        };
    }

    private static float facingPitch(Direction facing) {
        return switch (facing) {
            case UP -> -90f;
            case DOWN -> 90f;
            default -> 0f;
        };
    }

    private static float viewRangeFor(double blocks) {
        // Vanilla TextDisplay culls at viewRange * 64 * entityDistanceScaling; keep >= 1.0 so boards never vanish early
        return (float) Math.max(1.0, Math.min(16.0, Math.ceil(blocks / 64.0)));
    }

    /**
     * Exact local translation for a centered `" "` background-only {@code TEXT_DISPLAY} quad
     * of size {@code (w, h)} centered at local {@code (cx, cy)} at depth {@code zOffset}.
     */
    private static Vec spaceQuadTranslation(double cx, double cy, double w, double h, double zOffset) {
        return new Vec(cx - 0.1 * w, cy - 0.5 * h, zOffset);
    }

    private static Vec spaceQuadScale(double w, double h) {
        return new Vec(8.0 * w, 4.0 * h, 1.0);
    }

    // -------------------------------------------------------------------------
    // 1. Crisp 1-entity TEXT_DISPLAY server player-count popup
    // -------------------------------------------------------------------------

    public static final class CountTextDisplay {
        private final BoardGeometry geometry;
        private final int entityId;
        private final CachedPacket spawnPacket;
        private final CachedPacket destroyPacket;
        private final float baseScale;
        private final double yCenterOffset;
        private final double slideOffset;
        private final int fullBgArgb;
        private final int interpTicks;
        private final boolean glow;
        private final boolean shadow;
        private final float viewRange;

        private final Map<UUID, ViewerState> viewers = new ConcurrentHashMap<>();

        private static final class ViewerState {
            @Nullable Component lastText;
            byte lastOpacity;
            int lastBgArgb;
            boolean lastTargetVisible;
            boolean transformSentForTarget;
        }

        public CountTextDisplay(BoardGeometry geometry, CountSubDisplayDef def) {
            this.geometry = geometry;
            this.entityId = NEXT_ENTITY_ID.incrementAndGet();
            this.glow = def.glow;
            this.shadow = def.shadow;
            this.viewRange = viewRangeFor(def.viewDistance);
            this.baseScale = def.textScale > 0f ? def.textScale : Math.max(0.5f, def.fontScale * 0.35f);
            // Center single line vertically (default Minecraft line height ~0.225 blocks at scale 1.0)
            this.yCenterOffset = -0.1125 * this.baseScale;
            this.slideOffset = def.slideOffset;
            this.fullBgArgb = parseArgb(def.backgroundColor, 0x990D1117);
            this.interpTicks = def.fadeMs <= 0 ? 0 : Math.max(1, (int) Math.round(def.fadeMs / 50.0));

            Vec center = geometry.boardCenter().add(geometry.normal().mul(COUNT_TEXT_NORMAL_OFFSET));
            float yaw = facingYaw(geometry.facing());
            float pitch = facingPitch(geometry.facing());
            Pos spawnPos = new Pos(center.x(), center.y(), center.z(), yaw, pitch);
            this.spawnPacket = new CachedPacket(new SpawnEntityPacket(
                    entityId,
                    UUID.randomUUID(),
                    EntityType.TEXT_DISPLAY,
                    spawnPos,
                    yaw,
                    0,
                    Vec.ZERO
            ));
            this.destroyPacket = new CachedPacket(new DestroyEntitiesPacket(List.of(entityId)));
        }

        public BoardGeometry geometry() {
            return geometry;
        }

        public boolean isViewing(UUID uuid) {
            return viewers.containsKey(uuid);
        }

        public void update(Player player, Component text, double progress, boolean targetVisible) {
            if (player == null || !player.isOnline()) {
                return;
            }
            UUID uuid = player.getUuid();
            ViewerState st = viewers.get(uuid);
            double clamped = Math.max(0.0, Math.min(1.0, progress));
            byte opacity = toTextOpacityByte(clamped);
            int bgArgb = scaleAlpha(fullBgArgb, clamped);

            if (st == null) {
                st = new ViewerState();
                viewers.put(uuid, st);

                boolean startFull = interpTicks <= 0 && targetVisible && clamped >= 1.0;
                Vec initScale = startFull
                        ? new Vec(baseScale, baseScale, 1.0)
                        : new Vec(baseScale * 0.72, baseScale * 0.72, 1.0);
                Vec initTrans = startFull
                        ? new Vec(0.0, yCenterOffset, 0.0)
                        : new Vec(0.0, yCenterOffset + slideOffset, 0.0);

                MetadataHolder init = new MetadataHolder(entries -> {});
                init.setNotifyAboutChanges(false);
                init.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
                init.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, interpTicks);
                init.set(MetadataDef.Display.TRANSLATION, initTrans);
                init.set(MetadataDef.Display.SCALE, initScale);
                init.set(MetadataDef.Display.BILLBOARD_CONSTRAINTS, BILLBOARD_FIXED);
                if (glow) {
                    init.set(MetadataDef.Display.BRIGHTNESS_OVERRIDE, FULL_BRIGHTNESS);
                }
                init.set(MetadataDef.Display.VIEW_RANGE, viewRange);
                init.set(MetadataDef.Display.SHADOW_RADIUS, 0.0f);
                init.set(MetadataDef.Display.SHADOW_STRENGTH, 0.0f);
                init.set(MetadataDef.TextDisplay.TEXT, text);
                init.set(MetadataDef.TextDisplay.LINE_WIDTH, 200);
                init.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, bgArgb);
                init.set(MetadataDef.TextDisplay.TEXT_OPACITY, opacity);
                init.set(MetadataDef.TextDisplay.HAS_SHADOW, shadow);
                init.set(MetadataDef.TextDisplay.USE_DEFAULT_BACKGROUND_COLOR, false);
                init.set(MetadataDef.TextDisplay.IS_SEE_THROUGH, false);

                player.sendPacket(spawnPacket);
                player.sendPacket(new EntityMetaDataPacket(entityId, init.getEntries()));

                st.lastText = text;
                st.lastOpacity = opacity;
                st.lastBgArgb = bgArgb;
                st.lastTargetVisible = targetVisible;
                st.transformSentForTarget = startFull;
                return;
            }

            boolean triggerTransform = !st.transformSentForTarget || st.lastTargetVisible != targetVisible;
            boolean textChanged = !Objects.equals(st.lastText, text);
            boolean opacityChanged = st.lastOpacity != opacity;
            boolean bgChanged = st.lastBgArgb != bgArgb;

            if (!triggerTransform && !textChanged && !opacityChanged && !bgChanged) {
                return;
            }

            MetadataHolder delta = new MetadataHolder(entries -> {});
            delta.setNotifyAboutChanges(false);
            if (triggerTransform) {
                Vec targetScale = targetVisible
                        ? new Vec(baseScale, baseScale, 1.0)
                        : new Vec(baseScale * 0.72, baseScale * 0.72, 1.0);
                Vec targetTrans = targetVisible
                        ? new Vec(0.0, yCenterOffset, 0.0)
                        : new Vec(0.0, yCenterOffset + slideOffset, 0.0);
                delta.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
                delta.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, interpTicks);
                delta.set(MetadataDef.Display.TRANSLATION, targetTrans);
                delta.set(MetadataDef.Display.SCALE, targetScale);
                st.lastTargetVisible = targetVisible;
                st.transformSentForTarget = true;
            }
            if (textChanged) {
                delta.set(MetadataDef.TextDisplay.TEXT, text);
                st.lastText = text;
            }
            if (opacityChanged) {
                delta.set(MetadataDef.TextDisplay.TEXT_OPACITY, opacity);
                st.lastOpacity = opacity;
            }
            if (bgChanged) {
                delta.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, bgArgb);
                st.lastBgArgb = bgArgb;
            }
            player.sendPacket(new EntityMetaDataPacket(entityId, delta.getEntries()));
        }

        public void despawnFor(Player player) {
            if (player == null) return;
            if (viewers.remove(player.getUuid()) != null && player.isOnline()) {
                player.sendPacket(destroyPacket);
            }
        }

        public void forgetViewer(UUID uuid) {
            viewers.remove(uuid);
        }

        public void despawnAll() {
            List<UUID> ids = new ArrayList<>(viewers.keySet());
            viewers.clear();
            for (UUID uuid : ids) {
                Player p = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
                if (p != null && p.isOnline()) {
                    p.sendPacket(destroyPacket);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Frosted-glass backdrop + optional 4-strip accent border behind map boards
    // -------------------------------------------------------------------------

    public static final class BackdropDisplay {
        private record QuadSpec(int entityId, CachedPacket spawnPacket, double cx, double cy, double w, double h, double zOffset, int fullArgb) {
        }

        private final List<QuadSpec> quads;
        private final CachedPacket destroyPacket;
        private final boolean glow;
        private final float viewRange;
        private final Map<UUID, Integer> lastAlphaStepByViewer = new ConcurrentHashMap<>();

        public BackdropDisplay(BoardGeometry geometry, BackdropDef def, double viewDistance) {
            this.glow = def.glow;
            this.viewRange = viewRangeFor(viewDistance);

            int fillArgb = parseArgb(def.color, 0x880D1117);
            int borderArgb = def.borderColor != null && !def.borderColor.isBlank()
                    ? parseArgb(def.borderColor, 0)
                    : 0;
            double pad = Math.max(0.0, def.padding);
            double bw = geometry.widthTiles() + pad * 2.0;
            double bh = geometry.heightTiles() + pad * 2.0;

            Vec center = geometry.boardCenter();
            float yaw = facingYaw(geometry.facing());
            float pitch = facingPitch(geometry.facing());
            Pos spawnPos = new Pos(center.x(), center.y(), center.z(), yaw, pitch);

            List<QuadSpec> list = new ArrayList<>(5);
            List<Integer> ids = new ArrayList<>(5);

            // Center translucent fill quad (+0.0025 from wall, strictly behind invisible item-frame map at +0.0078)
            if (((fillArgb >>> 24) & 0xFF) > 0) {
                int id = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(id);
                list.add(new QuadSpec(id, buildSpawn(id, spawnPos, yaw), 0.0, 0.0, bw, bh, BACKDROP_FILL_Z, fillArgb));
            }

            // Optional 4 non-overlapping perimeter border strips (+0.0035 from wall, behind invisible map)
            double t = Math.max(0.0, def.borderThickness);
            if (((borderArgb >>> 24) & 0xFF) > 0 && t > 0.001) {
                double halfW = bw * 0.5;
                double halfH = bh * 0.5;
                // Top & bottom span full outer width (bw + 2*t)
                double outerW = bw + t * 2.0;
                int topId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(topId);
                list.add(new QuadSpec(topId, buildSpawn(topId, spawnPos, yaw), 0.0, halfH + t * 0.5, outerW, t, BACKDROP_BORDER_Z, borderArgb));

                int botId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(botId);
                list.add(new QuadSpec(botId, buildSpawn(botId, spawnPos, yaw), 0.0, -(halfH + t * 0.5), outerW, t, BACKDROP_BORDER_Z, borderArgb));

                // Left & right span inner height (bh)
                int leftId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(leftId);
                list.add(new QuadSpec(leftId, buildSpawn(leftId, spawnPos, yaw), -(halfW + t * 0.5), 0.0, t, bh, BACKDROP_BORDER_Z, borderArgb));

                int rightId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(rightId);
                list.add(new QuadSpec(rightId, buildSpawn(rightId, spawnPos, yaw), halfW + t * 0.5, 0.0, t, bh, BACKDROP_BORDER_Z, borderArgb));
            }

            this.quads = List.copyOf(list);
            this.destroyPacket = new CachedPacket(new DestroyEntitiesPacket(List.copyOf(ids)));
        }

        private static CachedPacket buildSpawn(int entityId, Pos spawnPos, float yaw) {
            return new CachedPacket(new SpawnEntityPacket(
                    entityId, UUID.randomUUID(), EntityType.TEXT_DISPLAY, spawnPos, yaw, 0, Vec.ZERO));
        }

        public void update(Player player, double fadeProgress) {
            if (player == null || !player.isOnline() || quads.isEmpty()) {
                return;
            }
            if (fadeProgress <= 0.0) {
                despawnFor(player);
                return;
            }
            UUID uuid = player.getUuid();
            int step = Math.min(16, Math.max(1, (int) Math.round(fadeProgress * 16.0)));
            Integer prev = lastAlphaStepByViewer.get(uuid);
            if (prev != null && prev == step) {
                return;
            }
            boolean firstSpawn = prev == null;
            lastAlphaStepByViewer.put(uuid, step);
            double frac = step / 16.0;

            for (QuadSpec q : quads) {
                int argb = scaleAlpha(q.fullArgb(), frac);
                if (firstSpawn) {
                    MetadataHolder init = new MetadataHolder(entries -> {});
                    init.setNotifyAboutChanges(false);
                    init.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
                    init.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, 2);
                    init.set(MetadataDef.Display.TRANSLATION, spaceQuadTranslation(q.cx(), q.cy(), q.w(), q.h(), q.zOffset()));
                    init.set(MetadataDef.Display.SCALE, spaceQuadScale(q.w(), q.h()));
                    init.set(MetadataDef.Display.BILLBOARD_CONSTRAINTS, BILLBOARD_FIXED);
                    if (glow) {
                        init.set(MetadataDef.Display.BRIGHTNESS_OVERRIDE, FULL_BRIGHTNESS);
                    }
                    init.set(MetadataDef.Display.VIEW_RANGE, viewRange);
                    init.set(MetadataDef.Display.SHADOW_RADIUS, 0.0f);
                    init.set(MetadataDef.Display.SHADOW_STRENGTH, 0.0f);
                    init.set(MetadataDef.TextDisplay.TEXT, SPACE_COMPONENT);
                    init.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, argb);
                    init.set(MetadataDef.TextDisplay.USE_DEFAULT_BACKGROUND_COLOR, false);
                    init.set(MetadataDef.TextDisplay.HAS_SHADOW, false);
                    init.set(MetadataDef.TextDisplay.IS_SEE_THROUGH, false);
                    player.sendPacket(q.spawnPacket());
                    player.sendPacket(new EntityMetaDataPacket(q.entityId(), init.getEntries()));
                } else {
                    MetadataHolder delta = new MetadataHolder(entries -> {});
                    delta.setNotifyAboutChanges(false);
                    delta.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, argb);
                    player.sendPacket(new EntityMetaDataPacket(q.entityId(), delta.getEntries()));
                }
            }
        }

        public void despawnFor(Player player) {
            if (player == null) return;
            if (lastAlphaStepByViewer.remove(player.getUuid()) != null && player.isOnline() && !quads.isEmpty()) {
                player.sendPacket(destroyPacket);
            }
        }

        public void forgetViewer(UUID uuid) {
            lastAlphaStepByViewer.remove(uuid);
        }

        public void despawnAll() {
            List<UUID> ids = new ArrayList<>(lastAlphaStepByViewer.keySet());
            lastAlphaStepByViewer.clear();
            if (quads.isEmpty()) return;
            for (UUID uuid : ids) {
                Player p = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
                if (p != null && p.isOnline()) {
                    p.sendPacket(destroyPacket);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Smooth 60-240 FPS gliding hover highlight (subtle sheen + glowing underline)
    // -------------------------------------------------------------------------

    public static final class HoverHighlightDisplay {
        public record ButtonRect(String id, double localCenterX, double localCenterY, double widthBlocks, double heightBlocks, int accentRgb) {
        }

        private final int sheenEntityId;
        private final int barEntityId;
        private final @Nullable CachedPacket sheenSpawn;
        private final @Nullable CachedPacket barSpawn;
        private final CachedPacket destroyPacket;
        private final float sheenAlpha;
        private final double underlineHeight;
        private final int interpTicks;
        private final boolean glow;
        private final float viewRange;

        private final Map<UUID, HoverState> viewers = new ConcurrentHashMap<>();

        private static final class HoverState {
            @Nullable String activeButtonId;
            boolean pendingFirstGlide;
            @Nullable ButtonRect lastRect;
            long despawnAtMs;
        }

        public HoverHighlightDisplay(BoardGeometry geometry, HoverHighlightDef def, double viewDistance) {
            this.sheenAlpha = Math.max(0.0f, Math.min(0.6f, def.sheenAlpha));
            this.underlineHeight = Math.max(0.0, def.underlineHeight);
            this.interpTicks = Math.max(1, (int) Math.round(Math.max(50, def.transitionMs) / 50.0));
            this.glow = def.glow;
            this.viewRange = viewRangeFor(viewDistance);

            Vec center = geometry.boardCenter();
            float yaw = facingYaw(geometry.facing());
            float pitch = facingPitch(geometry.facing());
            Pos spawnPos = new Pos(center.x(), center.y(), center.z(), yaw, pitch);

            List<Integer> ids = new ArrayList<>(2);
            if (this.sheenAlpha > 0.005f) {
                this.sheenEntityId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(sheenEntityId);
                this.sheenSpawn = new CachedPacket(new SpawnEntityPacket(
                        sheenEntityId, UUID.randomUUID(), EntityType.TEXT_DISPLAY, spawnPos, yaw, 0, Vec.ZERO));
            } else {
                this.sheenEntityId = -1;
                this.sheenSpawn = null;
            }
            if (this.underlineHeight > 0.002) {
                this.barEntityId = NEXT_ENTITY_ID.incrementAndGet();
                ids.add(barEntityId);
                this.barSpawn = new CachedPacket(new SpawnEntityPacket(
                        barEntityId, UUID.randomUUID(), EntityType.TEXT_DISPLAY, spawnPos, yaw, 0, Vec.ZERO));
            } else {
                this.barEntityId = -1;
                this.barSpawn = null;
            }
            this.destroyPacket = new CachedPacket(new DestroyEntitiesPacket(List.copyOf(ids)));
        }

        public boolean isEnabled() {
            return sheenEntityId >= 0 || barEntityId >= 0;
        }

        public void update(Player player, @Nullable ButtonRect target, long nowMs) {
            if (player == null || !player.isOnline() || !isEnabled()) {
                return;
            }
            UUID uuid = player.getUuid();
            HoverState st = viewers.get(uuid);

            if (target == null) {
                if (st == null) {
                    return;
                }
                if (st.despawnAtMs == 0L) {
                    // Start smooth collapse animation at 60-240 FPS, then despawn after interpTicks
                    ButtonRect ref = st.lastRect;
                    if (ref != null) {
                        double refBarY = ref.localCenterY() - ref.heightBlocks() * 0.5 - 0.025 - underlineHeight * 0.5;
                        sendTransform(player, ref.localCenterX(), ref.localCenterY(), 0.001, ref.heightBlocks(),
                                ref.localCenterX(), refBarY,
                                0.001, underlineHeight, 0, 0);
                    }
                    st.activeButtonId = null;
                    st.despawnAtMs = nowMs + (interpTicks * 50L) + 25L;
                    return;
                }
                if (nowMs >= st.despawnAtMs) {
                    despawnFor(player);
                }
                return;
            }

            int sheenArgb = (((int) Math.round(sheenAlpha * 255.0)) << 24) | (target.accentRgb() & 0xFFFFFF);
            int barArgb = 0xEE000000 | (target.accentRgb() & 0xFFFFFF);
            // Place the underline bar just below the button's bottom edge so it never overlaps/occludes map pixels
            double barY = target.localCenterY() - target.heightBlocks() * 0.5 - 0.025 - underlineHeight * 0.5;

            if (st == null) {
                st = new HoverState();
                st.activeButtonId = target.id();
                st.lastRect = target;
                st.pendingFirstGlide = true;
                st.despawnAtMs = 0L;
                viewers.put(uuid, st);

                // Spawn collapsed in width so tick+1 smoothly expands outward at 60-240 FPS.
                // Note: sheen sits BEHIND the map (-0.010) because Minecraft's TextDisplay background
                // RenderType writes to the depth buffer and would otherwise occlude map pixels behind it.
                double startW = Math.max(0.05, target.widthBlocks() * 0.15);
                if (sheenEntityId >= 0 && sheenSpawn != null) {
                    player.sendPacket(sheenSpawn);
                    player.sendPacket(buildQuadInitMeta(sheenEntityId,
                            target.localCenterX(), target.localCenterY(), startW, target.heightBlocks() + 0.06, BACKDROP_FILL_Z,
                            (0x04 << 24) | (target.accentRgb() & 0xFFFFFF)));
                }
                if (barEntityId >= 0 && barSpawn != null) {
                    player.sendPacket(barSpawn);
                    player.sendPacket(buildQuadInitMeta(barEntityId,
                            target.localCenterX(), barY, startW, underlineHeight, HOVER_BAR_Z,
                            (0x20 << 24) | (target.accentRgb() & 0xFFFFFF)));
                }
                return;
            }

            st.despawnAtMs = 0L;
            if (st.pendingFirstGlide || !target.id().equals(st.activeButtonId)) {
                st.pendingFirstGlide = false;
                st.activeButtonId = target.id();
                st.lastRect = target;
                sendTransform(player,
                        target.localCenterX(), target.localCenterY(), target.widthBlocks() + 0.06, target.heightBlocks() + 0.06,
                        target.localCenterX(), barY, target.widthBlocks(), underlineHeight,
                        sheenArgb, barArgb);
            }
        }

        private EntityMetaDataPacket buildQuadInitMeta(
                int entityId, double cx, double cy, double w, double h, double zOffset, int argb
        ) {
            MetadataHolder init = new MetadataHolder(entries -> {});
            init.setNotifyAboutChanges(false);
            init.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
            init.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, interpTicks);
            init.set(MetadataDef.Display.TRANSLATION, spaceQuadTranslation(cx, cy, w, h, zOffset));
            init.set(MetadataDef.Display.SCALE, spaceQuadScale(w, h));
            init.set(MetadataDef.Display.BILLBOARD_CONSTRAINTS, BILLBOARD_FIXED);
            if (glow) {
                init.set(MetadataDef.Display.BRIGHTNESS_OVERRIDE, FULL_BRIGHTNESS);
            }
            init.set(MetadataDef.Display.VIEW_RANGE, viewRange);
            init.set(MetadataDef.Display.SHADOW_RADIUS, 0.0f);
            init.set(MetadataDef.Display.SHADOW_STRENGTH, 0.0f);
            init.set(MetadataDef.TextDisplay.TEXT, SPACE_COMPONENT);
            init.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, argb);
            init.set(MetadataDef.TextDisplay.USE_DEFAULT_BACKGROUND_COLOR, false);
            init.set(MetadataDef.TextDisplay.HAS_SHADOW, false);
            init.set(MetadataDef.TextDisplay.IS_SEE_THROUGH, false);
            return new EntityMetaDataPacket(entityId, init.getEntries());
        }

        private void sendTransform(
                Player player,
                double sheenCx, double sheenCy, double sheenW, double sheenH,
                double barCx, double barCy, double barW, double barH,
                int sheenArgb, int barArgb
        ) {
            if (sheenEntityId >= 0) {
                MetadataHolder m = new MetadataHolder(entries -> {});
                m.setNotifyAboutChanges(false);
                m.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
                m.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, interpTicks);
                m.set(MetadataDef.Display.TRANSLATION, spaceQuadTranslation(sheenCx, sheenCy, sheenW, sheenH, BACKDROP_FILL_Z));
                m.set(MetadataDef.Display.SCALE, spaceQuadScale(sheenW, sheenH));
                m.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, sheenArgb);
                player.sendPacket(new EntityMetaDataPacket(sheenEntityId, m.getEntries()));
            }
            if (barEntityId >= 0) {
                MetadataHolder m = new MetadataHolder(entries -> {});
                m.setNotifyAboutChanges(false);
                m.set(MetadataDef.Display.INTERPOLATION_DELAY, 0);
                m.set(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION, interpTicks);
                m.set(MetadataDef.Display.TRANSLATION, spaceQuadTranslation(barCx, barCy, barW, barH, HOVER_BAR_Z));
                m.set(MetadataDef.Display.SCALE, spaceQuadScale(barW, barH));
                m.set(MetadataDef.TextDisplay.BACKGROUND_COLOR, barArgb);
                player.sendPacket(new EntityMetaDataPacket(barEntityId, m.getEntries()));
            }
        }

        public void despawnFor(Player player) {
            if (player == null) return;
            if (viewers.remove(player.getUuid()) != null && player.isOnline() && isEnabled()) {
                player.sendPacket(destroyPacket);
            }
        }

        public void forgetViewer(UUID uuid) {
            viewers.remove(uuid);
        }

        public void despawnAll() {
            List<UUID> ids = new ArrayList<>(viewers.keySet());
            viewers.clear();
            if (!isEnabled()) return;
            for (UUID uuid : ids) {
                Player p = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
                if (p != null && p.isOnline()) {
                    p.sendPacket(destroyPacket);
                }
            }
        }
    }
}
