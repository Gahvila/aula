package net.gahvila.aula.boards;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.utils.Direction;
import net.minestom.server.utils.Rotation;
import org.jetbrains.annotations.Nullable;

/**
 * 3D placement and exact ray-plane intersection math for multi-tile virtual map boards.
 *
 * <p>Follows standard Minecraft block coordinates: {@code topLeft} is the air block holding the
 * top-left virtual item frame tile, {@code facing} is the outward surface normal toward the viewer,
 * {@code down} is the board's downward tile axis (default {@link Direction#DOWN} for vertical walls),
 * and {@code right = facing × down}.</p>
 */
public final class BoardGeometry {

    public static final int TILE_SIZE = 128;
    // Vanilla item frame map face sits 1/16 block (0.0625) in front of the supporting block face,
    // which is 0.5 - 0.0625 = 0.4375 behind the air block's center along the outward normal.
    private static final double PLANE_OFFSET_FROM_CENTER = 0.4375;

    private final int topLeftX;
    private final int topLeftY;
    private final int topLeftZ;
    private final Direction facing;
    private final Direction down;
    private final int widthTiles;
    private final int heightTiles;

    private final Vec normal;
    private final Vec right;
    private final Vec downVec;
    private final Vec planeOrigin;
    private final Vec boardCenter;
    private final Rotation itemRotation;

    // Primitive copies for zero-allocation hot-path distance & raycast math
    private final double originX, originY, originZ;
    private final double normalX, normalY, normalZ;
    private final double rightX, rightY, rightZ;
    private final double downX, downY, downZ;

    public BoardGeometry(int topLeftX, int topLeftY, int topLeftZ, Direction facing, @Nullable Direction down, int widthTiles, int heightTiles) {
        if (widthTiles <= 0 || heightTiles <= 0) {
            throw new IllegalArgumentException("Board dimensions must be positive: " + widthTiles + "x" + heightTiles);
        }
        this.topLeftX = topLeftX;
        this.topLeftY = topLeftY;
        this.topLeftZ = topLeftZ;
        this.facing = facing;
        this.down = resolveDown(facing, down);
        this.widthTiles = widthTiles;
        this.heightTiles = heightTiles;

        this.normal = facing.vec();
        this.downVec = this.down.vec();
        // Cross product N x D gives viewer's right vector across all 6 faces
        this.right = normal.cross(downVec);
        if (right.lengthSquared() < 0.5) {
            throw new IllegalArgumentException("Board down direction " + this.down + " cannot be parallel to facing " + facing);
        }

        // Top-left pixel (0, 0) lies on the map plane at tile (0, 0)'s top-left corner
        Vec tlBlockCenter = new Vec(topLeftX + 0.5, topLeftY + 0.5, topLeftZ + 0.5);
        this.planeOrigin = tlBlockCenter
                .sub(normal.mul(PLANE_OFFSET_FROM_CENTER))
                .sub(right.mul(0.5))
                .sub(downVec.mul(0.5));

        this.boardCenter = planeOrigin
                .add(right.mul(widthTiles * 0.5))
                .add(downVec.mul(heightTiles * 0.5));

        this.itemRotation = resolveItemRotation(this.facing, this.down);

        this.originX = planeOrigin.x();
        this.originY = planeOrigin.y();
        this.originZ = planeOrigin.z();
        this.normalX = normal.x();
        this.normalY = normal.y();
        this.normalZ = normal.z();
        this.rightX = right.x();
        this.rightY = right.y();
        this.rightZ = right.z();
        this.downX = downVec.x();
        this.downY = downVec.y();
        this.downZ = downVec.z();
    }

    public int topLeftX() {
        return topLeftX;
    }

    public int topLeftY() {
        return topLeftY;
    }

    public int topLeftZ() {
        return topLeftZ;
    }

    public Direction facing() {
        return facing;
    }

    public Direction down() {
        return down;
    }

    public int widthTiles() {
        return widthTiles;
    }

    public int heightTiles() {
        return heightTiles;
    }

    public int pixelWidth() {
        return widthTiles * TILE_SIZE;
    }

    public int pixelHeight() {
        return heightTiles * TILE_SIZE;
    }

    public int tileCount() {
        return widthTiles * heightTiles;
    }

    public Vec normal() {
        return normal;
    }

    public Vec right() {
        return right;
    }

    public Vec downVec() {
        return downVec;
    }

    public Vec planeOrigin() {
        return planeOrigin;
    }

    public Vec boardCenter() {
        return boardCenter;
    }

    public Rotation itemRotation() {
        return itemRotation;
    }

    /**
     * Exact block center position for tile {@code (col, row)} used when spawning virtual item frames.
     */
    public Pos tileSpawnPos(int col, int row) {
        int bx = topLeftX + col * (int) Math.round(right.x()) + row * (int) Math.round(downVec.x());
        int by = topLeftY + col * (int) Math.round(right.y()) + row * (int) Math.round(downVec.y());
        int bz = topLeftZ + col * (int) Math.round(right.z()) + row * (int) Math.round(downVec.z());
        return new Pos(bx + 0.5, by + 0.5, bz + 0.5);
    }

    /**
     * Shortest Euclidean distance squared from {@code point} to the board's 3D rectangle (zero allocations).
     */
    public double distanceSquaredTo(Point point) {
        double px = point.x();
        double py = point.y();
        double pz = point.z();
        double relX = px - originX;
        double relY = py - originY;
        double relZ = pz - originZ;
        double u = clamp(relX * rightX + relY * rightY + relZ * rightZ, 0.0, widthTiles);
        double v = clamp(relX * downX + relY * downY + relZ * downZ, 0.0, heightTiles);
        double dx = px - (originX + rightX * u + downX * v);
        double dy = py - (originY + rightY * u + downY * v);
        double dz = pz - (originZ + rightZ * u + downZ * v);
        return dx * dx + dy * dy + dz * dz;
    }

    public boolean isWithinDistance(Point point, double maxDistance) {
        return distanceSquaredTo(point) <= maxDistance * maxDistance;
    }

    public boolean isWithinDistanceSquared(Point point, double maxDistanceSq) {
        return distanceSquaredTo(point) <= maxDistanceSq;
    }

    /**
     * Conservative visibility test: returns {@code true} when the player is in front of this board's
     * plane and looking within a wide ~107° half-angle cone of the board center (wider than max FOV),
     * or standing within 3 blocks. Used to avoid sending intermediate dissolve animations to players
     * walking past with their back turned.
     */
    public boolean isPotentiallyVisibleTo(double eyeX, double eyeY, double eyeZ, float yaw, float pitch) {
        double frontDist = (eyeX - originX) * normalX + (eyeY - originY) * normalY + (eyeZ - originZ) * normalZ;
        if (frontDist < -0.5) {
            return false;
        }
        double toX = boardCenter.x() - eyeX;
        double toY = boardCenter.y() - eyeY;
        double toZ = boardCenter.z() - eyeZ;
        double distSq = toX * toX + toY * toY + toZ * toZ;
        if (distSq < 9.0) {
            return true;
        }
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double cosPitch = Math.cos(pitchRad);
        double lookX = -Math.sin(yawRad) * cosPitch;
        double lookY = -Math.sin(pitchRad);
        double lookZ = Math.cos(yawRad) * cosPitch;
        double dot = lookX * toX + lookY * toY + lookZ * toZ;
        return dot >= -0.30 * Math.sqrt(distSq);
    }

    /**
     * Intersects a player's look ray (starting at {@code eyePos}) against the front face of this board.
     *
     * @return hit record with pixel coordinates {@code (0..pixelWidth-1, 0..pixelHeight-1)}, or {@code null} if missed
     */
    public @Nullable RaycastHit raycast(Pos eyePos, double maxDistance) {
        return raycast(eyePos.x(), eyePos.y(), eyePos.z(), eyePos.yaw(), eyePos.pitch(), maxDistance);
    }

    public @Nullable RaycastHit raycast(
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            double maxDistance
    ) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double cosPitch = Math.cos(pitchRad);
        double dx = -Math.sin(yawRad) * cosPitch;
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * cosPitch;

        // Player must look toward the front surface (against outward normal)
        double denom = dx * normalX + dy * normalY + dz * normalZ;
        if (denom >= -1.0e-4) {
            return null;
        }

        double ox = originX - eyeX;
        double oy = originY - eyeY;
        double oz = originZ - eyeZ;
        double t = (ox * normalX + oy * normalY + oz * normalZ) / denom;
        if (t < 0.0 || t > maxDistance) {
            return null;
        }

        double hitX = eyeX + dx * t;
        double hitY = eyeY + dy * t;
        double hitZ = eyeZ + dz * t;

        double rx = hitX - originX;
        double ry = hitY - originY;
        double rz = hitZ - originZ;

        double u = rx * rightX + ry * rightY + rz * rightZ;
        double v = rx * downX + ry * downY + rz * downZ;

        if (u < 0.0 || u >= widthTiles || v < 0.0 || v >= heightTiles) {
            return null;
        }

        int px = Math.min(pixelWidth() - 1, Math.max(0, (int) Math.floor(u * TILE_SIZE)));
        int py = Math.min(pixelHeight() - 1, Math.max(0, (int) Math.floor(v * TILE_SIZE)));
        return new RaycastHit(t, px, py, new Vec(hitX, hitY, hitZ));
    }

    public record RaycastHit(double distance, int pixelX, int pixelY, Vec worldPoint) {
    }

    private static Direction resolveDown(Direction facing, @Nullable Direction configured) {
        if (configured != null && configured != facing && configured != facing.opposite()) {
            return configured;
        }
        return switch (facing) {
            case UP -> Direction.SOUTH;
            case DOWN -> Direction.NORTH;
            default -> Direction.DOWN;
        };
    }

    private static Rotation resolveItemRotation(Direction facing, Direction down) {
        if (facing.horizontal()) {
            return Rotation.NONE;
        }
        if (facing == Direction.UP) {
            return switch (down) {
                case SOUTH -> Rotation.NONE;
                case WEST -> Rotation.CLOCKWISE;
                case NORTH -> Rotation.FLIPPED;
                case EAST -> Rotation.COUNTER_CLOCKWISE;
                default -> Rotation.NONE;
            };
        }
        // Ceiling (facing DOWN)
        return switch (down) {
            case NORTH -> Rotation.NONE;
            case EAST -> Rotation.CLOCKWISE;
            case SOUTH -> Rotation.FLIPPED;
            case WEST -> Rotation.COUNTER_CLOCKWISE;
            default -> Rotation.NONE;
        };
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
