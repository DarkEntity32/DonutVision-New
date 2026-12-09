package dev.donutvision;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * DonutVision Schematic Printer. It reads the placed schematic's virtual world,
 * NOT Litematica Easy Place / its hotkeys or click handler.
 *
 * The player opts in using the DonutVision GUI or F12, then HOLDS RMB. On each
 * attempt we find a missing block near the player, select the correct item from
 * hotbar slots 1..9, and use a normal client interaction against a visible real
 * neighbor. The server performs its usual distance and placement checks.
 *
 * Optional experimental AirPlace sends a regular use-on-block interaction
 * targeting the requested empty schematic cell. Some vanilla-compatible servers
 * may accept it, but server protection plugins can reject it. No reach spoofing
 * or local block editing is performed. Complex directional states may differ.
 */
public final class SchematicAssist {
    private static final double VANILLA_REACH = 4.5;
    private static final int MAX_SCAN = 5;
    private static final int HOTBAR_PREVIEW_RANGE = 10;
    // 20 client ticks per second: 40/s means at most two attempts each tick.
    // This is a requested rate, not a promise that a multiplayer server accepts it.
    private static final int MIN_PLACE_RATE = 4;
    private static final int MAX_PLACE_RATE = 40;
    private static final int MAX_ATTEMPTS_PER_TICK = 2;
    private static final int NO_TARGET_RETRY_TICKS = 4;
    private static final int RETRY_DELAY_TICKS = 25;
    private static final int PREVIEW_SCAN_BUDGET = 320;
    private static final BlockPos[] NEAR_FIRST = orderedOffsets(MAX_SCAN, false);
    private static final BlockPos[] AIR_FIRST = orderedOffsets(MAX_SCAN, true);
    private static final BlockPos[] PREVIEW = orderedOffsets(HOTBAR_PREVIEW_RANGE, false);

    private static boolean enabled;
    private static boolean airFirst = true;
    private static boolean airPlaceEnabled = false;
    private static double radius = VANILLA_REACH;
    private static int placeRate = 20; // 5x faster than the original 5-tick delay
    private static double placementCredits;
    private static int previewCursor;
    private static BlockPos previewOrigin;
    private static String status = "OFF";
    private static boolean reflected;
    private static Method worldGetter;
    private static String reflectionError = "";
    private static Level lastSchematic;
    private static long ticks;
    private static long nextAttempt;
    private static long clickUntil;
    private static final Map<Long, Long> attemptedPositions = new HashMap<>();

    private SchematicAssist() {}

    public static boolean enabled() { return enabled; }
    public static boolean litematicaLoaded() {
        return FabricLoader.getInstance().isModLoaded("litematica");
    }
    public static String status() { return status; }
    public static boolean airPlaceEnabled() { return airPlaceEnabled; }
    public static void setAirPlaceEnabled(boolean enabled) { airPlaceEnabled = enabled; }
    public static void toggleAirPlaceEnabled() {
        airPlaceEnabled = !airPlaceEnabled;
        ClientSettings.save();
    }
    public static boolean airFirst() { return airFirst; }
    public static void setAirFirst(boolean value) { airFirst = value; }
    public static void toggleAirFirst() {
        airFirst = !airFirst;
        ClientSettings.save();
    }
    public static int placeRate() { return placeRate; }
    public static String placeRateLabel() { return placeRate + " blocks/s"; }
    public static void setPlaceRate(int value) {
        placeRate = Math.max(MIN_PLACE_RATE, Math.min(MAX_PLACE_RATE, value));
    }
    public static double snapRadius() { return radius; }
    public static void setSnapRadius(double value) {
        if (Double.isFinite(value)) radius = Math.max(1.5, Math.min(VANILLA_REACH, value));
    }
    public static void toggle() { setEnabled(!enabled); }
    public static void setEnabled(boolean value) {
        enabled = value;
        nextAttempt = 0;
        clickUntil = 0;
        placementCredits = 0;
        attemptedPositions.clear();
        previewCursor = 0;
        previewOrigin = null;
        status = enabled ? "ON - hold RMB to build" : "OFF - normal block placing";
    }

    /**
     * Called at the head of Minecraft.startUseItem. Never swallow the RMB use
     * when the printer is disabled or no schematic world is accessible.
     * When armed and a schematic exists, the printer owns the RMB action:
     * clicking a random block won't accidentally place an incorrect item.
     */
    public static boolean handleUse(Minecraft mc) {
        if (!enabled || !litematicaLoaded() || mc.player == null || mc.level == null
                || mc.screen != null || Freecam.active() || mc.gameMode == null
                || mc.gameMode.isSpectator()) return false;
        if (schematicWorld() == null) return false;
        clickUntil = ticks + 4;
        return true;
    }

    public static void tick(Minecraft mc) {
        ticks++;
        if (!enabled) return;
        if (mc.player == null || mc.level == null || mc.gameMode == null
                || mc.gameMode.isSpectator()) { status = "No game world"; return; }
        if (!litematicaLoaded()) { status = "Litematica is not installed"; return; }
        if (mc.screen != null || Freecam.active()) {
            placementCredits = 0;
            return;
        }

        Level schematic = schematicWorld();
        if (schematic == null) {
            status = reflectionError.isEmpty()
                    ? "No Litematica schematic world"
                    : "Cannot read Litematica (see log)";
            placementCredits = 0;
            return;
        }
        if (schematic != lastSchematic) {
            lastSchematic = schematic;
            attemptedPositions.clear();
            previewOrigin = null;
            previewCursor = 0;
            placementCredits = 0;
        }
        if (!mc.options.keyUse.isDown() && ticks > clickUntil) {
            placementCredits = 0; // never queue a burst after RMB is released
            status = "ON - hold RMB to build (" + placeRate + "/s)";
            return;
        }
        if (ticks % 20 == 0) {
            attemptedPositions.entrySet().removeIf(entry -> entry.getValue() <= ticks);
        }

        // Fixed-delay placement (5 ticks per block) was capped at 4/s. Now a
        // token bucket makes speed user-configurable without timer threads or
        // unbounded packet bursts. Credits are capped at two placements/tick.
        placementCredits = Math.min(MAX_ATTEMPTS_PER_TICK,
                placementCredits + placeRate / 20.0);
        if (ticks < nextAttempt || placementCredits < 1.0) return;
        int budget = Math.min(MAX_ATTEMPTS_PER_TICK, (int) placementCredits);

        SearchResult lastSearch = null;
        int placedThisTick = 0;
        for (int attempts = 0; attempts < budget; attempts++) {
            SearchResult search = findPlaceable(mc, schematic);
            lastSearch = search;
            if (search.placeable() == null) break;

            Candidate candidate = search.placeable();
            int selected = mc.player.getInventory().getSelectedSlot();
            if (selected != candidate.hotbarSlot()) {
                mc.player.getInventory().setSelectedSlot(candidate.hotbarSlot());
                // Keep one tick for held-slot synchronization with the server.
                nextAttempt = ticks + 1;
                status = "Hotbar -> " + (candidate.hotbarSlot() + 1)
                        + " | Printer " + placeRate + "/s";
                return;
            }

            InteractionResult result = mc.gameMode.useItemOn(
                    mc.player, InteractionHand.MAIN_HAND, candidate.hit());
            attemptedPositions.put(candidate.pos().asLong(), ticks + RETRY_DELAY_TICKS);
            placementCredits -= 1.0;
            if (result.consumesAction()) {
                mc.player.swing(InteractionHand.MAIN_HAND);
                placedThisTick++;
                status = (candidate.airPlace() ? "AirPlace" : "Printer")
                        + " " + placeRate + "/s: " + candidate.pos().toShortString();
            } else {
                status = "Placement refused (server or support)";
                nextAttempt = ticks + NO_TARGET_RETRY_TICKS;
                return;
            }
        }
        // If at least one attempt succeeded, check again next tick. Do not
        // do a second expensive preview pass just because the next candidate
        // happened to be unavailable on this same tick.
        if (placedThisTick > 0 || lastSearch == null || lastSearch.placeable() != null) return;

        HotbarTarget missing = findMissingItem(mc, schematic);
        if (missing != null) {
            int selected = mc.player.getInventory().getSelectedSlot();
            if (selected != missing.slot()) {
                mc.player.getInventory().setSelectedSlot(missing.slot());
                status = "Hotbar -> " + (missing.slot() + 1)
                        + " (move closer / add support)";
            } else {
                status = "Item ready in slot " + (selected + 1)
                        + "; move closer / add support";
            }
        } else if (lastSearch.missingItems()) {
            status = "Required blocks missing in hotbar 1-9";
        } else if (lastSearch.hasTargets()) {
            status = airPlaceEnabled ? "AirPlace: no clear reachable target"
                    : "AirPlace OFF: blocks need support";
        } else {
            status = "No unfinished schematic near player";
        }
        nextAttempt = ticks + NO_TARGET_RETRY_TICKS;
    }

    /**
     * Cached, distance-ordered offsets avoid rebuilding the full 3D scan list
     * on every right-click. Air-first prefers higher reachable positions, but
     * Optionally attempts direct AirPlace for missing cells without support.
     */
    private static BlockPos[] orderedOffsets(int range, boolean upperFirst) {
        List<BlockPos> offsets = new ArrayList<>();
        for (int dy = -range; dy <= range; dy++) {
            for (int dx = -range; dx <= range; dx++) {
                for (int dz = -range; dz <= range; dz++) {
                    // Eye-to-center varies by <1 block as the player moves.
                    // Extremely far cube corners can never be within reach.
                    if (range == MAX_SCAN) {
                        double cutoff = range + 1.5;
                        if (dx * dx + dy * dy + dz * dz > cutoff * cutoff) continue;
                    }
                    offsets.add(new BlockPos(dx, dy, dz));
                }
            }
        }
        Comparator<BlockPos> cmp = Comparator.comparingDouble(pos -> {
            double distance = pos.getX() * pos.getX() + pos.getY() * pos.getY()
                    + pos.getZ() * pos.getZ();
            // Preference only; the placement checks below still enforce reach.
            return upperFirst ? distance - pos.getY() * 2.4 : distance;
        });
        offsets.sort(cmp);
        return offsets.toArray(new BlockPos[0]);
    }

    private static SearchResult findPlaceable(Minecraft mc, Level schematic) {
        Vec3 eye = mc.player.getEyePosition();
        BlockPos origin = BlockPos.containing(eye);
        boolean hasTargets = false;
        boolean missingItems = false;
        double buildReach = Math.min(VANILLA_REACH, radius);
        BlockPos[] offsets = airFirst ? AIR_FIRST : NEAR_FIRST;

        for (BlockPos delta : offsets) {
            BlockPos pos = origin.offset(delta.getX(), delta.getY(), delta.getZ());
            // Check the cheap distance / retry constraints first.
            if (Vec3.atCenterOf(pos).distanceToSqr(eye) > (buildReach + 0.6)
                    * (buildReach + 0.6)) continue;
            if (attemptedPositions.containsKey(pos.asLong())) continue;
            if (!mc.level.hasChunkAt(pos) || !mc.level.getBlockState(pos).isAir()) continue;
            if (mc.player.getBoundingBox().intersects(new AABB(pos))) continue;
            BlockState desired = schematic.getBlockState(pos);
            if (desired.isAir()) continue;
            hasTargets = true;
            int slot = hotbarSlot(mc, desired.getBlock().asItem());
            if (slot == -1) { missingItems = true; continue; }
            BlockHitResult face = findVisibleSupport(mc, eye, pos, buildReach);
            if (face != null) {
                return new SearchResult(new Candidate(pos, slot, face, false), true, missingItems);
            }
            // Actual air-place request, NOT just "Air-first" sorting. It does not
            // change world data locally or hide actions from the server.
            if (airPlaceEnabled) {
                BlockHitResult air = airHit(mc, eye, pos, buildReach);
                if (air != null) {
                    return new SearchResult(new Candidate(pos, slot, air, true), true, missingItems);
                }
            }
        }
        return new SearchResult(null, hasTargets, missingItems);
    }

    /**
     * Preview scanning is deliberately spread over multiple ticks. Previously
     * a failed placement triggered a second 9,261-block scan in one frame.
     */
    private static HotbarTarget findMissingItem(Minecraft mc, Level schematic) {
        BlockPos origin = BlockPos.containing(mc.player.getEyePosition());
        if (!origin.equals(previewOrigin)) {
            previewOrigin = origin;
            previewCursor = 0;
        }
        for (int i = 0; i < PREVIEW_SCAN_BUDGET; i++) {
            BlockPos delta = PREVIEW[previewCursor];
            previewCursor = (previewCursor + 1) % PREVIEW.length;
            BlockPos pos = origin.offset(delta.getX(), delta.getY(), delta.getZ());
            if (!mc.level.hasChunkAt(pos) || !mc.level.getBlockState(pos).isAir()) continue;
            BlockState desired = schematic.getBlockState(pos);
            if (desired.isAir()) continue;
            int slot = hotbarSlot(mc, desired.getBlock().asItem());
            if (slot >= 0) return new HotbarTarget(slot);
        }
        return null;
    }

    private static int hotbarSlot(Minecraft mc, Item desired) {
        int selected = mc.player.getInventory().getSelectedSlot();
        ItemStack held = mc.player.getInventory().getItem(selected);
        if (!held.isEmpty() && held.getItem() == desired) return selected;
        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = mc.player.getInventory().getItem(slot);
            if (!stack.isEmpty() && stack.getItem() == desired) return slot;
        }
        return -1;
    }

    private static BlockHitResult findVisibleSupport(Minecraft mc, Vec3 eye, BlockPos target,
                                                      double buildReach) {
        for (Direction side : new Direction[]{Direction.UP, Direction.NORTH,
                Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}) {
            BlockPos neighbor = target.relative(side.getOpposite());
            if (!mc.level.hasChunkAt(neighbor)) continue;
            BlockState existing = mc.level.getBlockState(neighbor);
            if (existing.isAir() || mc.level.getBlockEntity(neighbor) != null) continue;
            Vec3 click = new Vec3(target.getX() + 0.5 - 0.5 * side.getStepX(),
                    target.getY() + 0.5 - 0.5 * side.getStepY(),
                    target.getZ() + 0.5 - 0.5 * side.getStepZ());
            if (eye.distanceToSqr(click) > buildReach * buildReach) continue;
            Vec3 inside = click.add(-side.getStepX() * 0.02,
                    -side.getStepY() * 0.02, -side.getStepZ() * 0.02);
            BlockHitResult ray = mc.level.clip(new ClipContext(
                    eye, inside, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
            if (ray.getType() != HitResult.Type.BLOCK
                    || !ray.getBlockPos().equals(neighbor)
                    || ray.getDirection() != side) continue;
            return new BlockHitResult(click, side, neighbor, false);
        }
        return null;
    }

    /**
     * Tries a vanilla use-on-block packet with the target cell itself as the
     * interaction position. The server may reject this, especially on protected
     * multiplayer servers. Require an unobstructed ray and normal reach.
     */
    private static BlockHitResult airHit(Minecraft mc, Vec3 eye, BlockPos target,
                                         double buildReach) {
        Vec3 center = Vec3.atCenterOf(target);
        if (eye.distanceToSqr(center) > buildReach * buildReach) return null;
        HitResult ray = mc.level.clip(new ClipContext(eye, center,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
        if (ray.getType() != HitResult.Type.MISS) return null;

        // For replaceable air the BlockPlaceContext uses the clicked cell.
        // UP is a stable face for basic blocks; directional blocks may still
        // require manual placement or Litematica's own orientation handling.
        return new BlockHitResult(center, Direction.UP, target, false);
    }

    private static Level schematicWorld() {
        if (!reflected) {
            reflected = true;
            for (String name : new String[]{
                    "fi.dy.masa.litematica.world.SchematicWorldHandler",
                    "litematica.world.SchematicWorldHandler"}) {
                try {
                    worldGetter = Class.forName(name).getMethod("getSchematicWorld");
                    reflectionError = "";
                    break;
                } catch (ReflectiveOperationException e) {
                    reflectionError = e.getClass().getSimpleName() + " for " + name;
                }
            }
            if (worldGetter == null) {
                System.err.println("[DonutVision/Printer] " + reflectionError);
            }
        }
        if (worldGetter == null) return null;
        try {
            Object value = worldGetter.invoke(null);
            if (value instanceof Level level) return level;
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            reflectionError = e.toString();
            System.err.println("[DonutVision/Printer] Failed to read schematic: " + e);
            return null;
        }
    }

    private record Candidate(BlockPos pos, int hotbarSlot, BlockHitResult hit,
                             boolean airPlace) {}
    private record SearchResult(Candidate placeable, boolean hasTargets, boolean missingItems) {}
    private record HotbarTarget(int slot) {}
}
