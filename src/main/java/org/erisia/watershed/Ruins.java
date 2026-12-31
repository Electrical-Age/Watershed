package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.zombie.ZombieVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.FeaturePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.common.Tags;
import org.erisia.watershed.core.Cells;
import org.erisia.watershed.core.Hash;
import org.erisia.watershed.core.RuinShape;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Villages a lake reaches into, when their land is new (Baughn 1588280245188960420, 1588285409580810242): the houses standing
 * in it are ruins, and nobody lives there. Whether a village is new is settled once, when its first chunk is painted; the rest
 * follows from the place alone, so a house over a chunk border fits together whatever order its chunks are painted in.
 */
final class Ruins {
    /** A house is a ruin with this share of its columns under water. */
    static final double WET = 0.25;
    /** Land players have been near for longer than this (ticks) stays as it is: too short to build or leave anything. */
    static final long FRESH = 200;
    /** Narrower pieces are lamp posts and the marks villagers and animals come from, not houses. */
    static final int HOUSE = 4;
    /** By start chunk: is it a village with a lake in it that was new when its first chunk was painted (world/watershed/villages.txt)? */
    static final Map<Long, Boolean> villages = new HashMap<>();
    /** Painted village chunks whose people aren't loaded yet: they come from disk some ticks after the chunk (not kept
     *  over a restart in those ticks: they stay then). */
    static final Set<Long> waiting = new HashSet<>();
    /** Its rubble lies this far round a house. */
    static final int SPILL = 2;
    /** What a block has weathered to, by what it was made of: whole, broken to a slab or a stair. */
    record Kit(Block block, Block slab, Block stairs) {
    }

    static final Kit WOOD = new Kit(Blocks.SPRUCE_PLANKS, Blocks.SPRUCE_SLAB, Blocks.SPRUCE_STAIRS),
        SAND = new Kit(Blocks.SANDSTONE, Blocks.SANDSTONE_SLAB, Blocks.SANDSTONE_STAIRS),
        STONE = new Kit(Blocks.MOSSY_COBBLESTONE, Blocks.MOSSY_COBBLESTONE_SLAB, Blocks.MOSSY_COBBLESTONE_STAIRS);

    /** A ruined house: its box, the height of its floor (the lowest blocks standing on the ground) and of the lake's top block. */
    record House(BoundingBox box, int floor, int water) {
        boolean in(int x, int z) {
            return near(x, z, 0);
        }

        boolean near(int x, int z, int by) {
            return x >= box.minX() - by && x <= box.maxX() + by && z >= box.minZ() - by && z <= box.maxZ() + by;
        }

        /** The highest block its walls still have over (x, z). */
        int cut(int x, int z) {
            return floor + RuinShape.height(box.minX(), box.minZ(), box.maxX(), box.maxZ(), box.maxY() - floor, x, z);
        }
    }

    private Ruins() {
    }

    /** Is the block in one of the boxes, or in the ground under it? */
    static boolean in(List<BoundingBox> boxes, int x, int y, int z) {
        for (BoundingBox b : boxes) if (x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ() && y <= b.maxY()) return true;
        return false;
    }

    /** The houses, lamp posts and the like of any village within a chunk of this one, whole or not: their posts aren't trees. */
    static List<BoundingBox> boxes(ServerLevel level, LevelChunk c) {
        return pieces(level, c, StructureTemplatePool.Projection.RIGID, 16, false).stream().map(PoolElementStructurePiece::getBoundingBox).toList();
    }

    /** The highest block of water over the column in the lake's mean state, or MIN_VALUE: no lake there. */
    static int water(ServerLevel level, int x, int z) {
        int l = Lakes.lakeAt(x, z);
        return l < 0 || Lakes.frozen(level, l) ? Integer.MIN_VALUE :
            // (never over the spill's block, however high the mean state stands over it: the reservoir ends there)
            Math.min(Lakes.topOf(Lakes.hy.eqStage[l], Lakes.hy.lakes[l].spill()), (int) Math.floor(Lakes.hy.lakes[l].spill()));
    }

    static void load(Path dir) throws IOException {
        villages.clear();
        waiting.clear();
        // (nothing painted: the land starts afresh, whatever was settled before)
        if (!Files.exists(dir.resolve("painted.txt"))) Files.deleteIfExists(dir.resolve("villages.txt"));
        Watershed.readLines(dir.resolve("villages.txt"), f -> villages.put(Long.parseLong(f[0]), f[1].equals("1")));
    }

    /** Has the village a lake in it, and is all of it new: none of it painted before now, nor known to players? */
    private static boolean fresh(ServerLevel level, LevelChunk c, StructureStart st) {
        return villages.computeIfAbsent(st.getChunkPos().pack(), key -> {
            boolean fresh = lake(st.getBoundingBox()) && unknown(level, c, st.getBoundingBox());
            try {
                Files.writeString(Watershed.dir.resolve("villages.txt"), key + " " + (fresh ? 1 : 0) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ex) {
                Watershed.LOG.warn("Watershed: villages.txt", ex);
            }
            return fresh;
        });
    }

    private static boolean lake(BoundingBox b) {
        for (int x = b.minX(); x <= b.maxX(); x += Cells.CELL)
            for (int z = b.minZ(); z <= b.maxZ(); z += Cells.CELL) if (Lakes.lakeAt(x, z) >= 0) return true;
        return false;
    }

    /** The chunks that aren't loaded are asked for on disk, all at once (once per village with a lake). */
    private static boolean unknown(ServerLevel level, LevelChunk c, BoundingBox b) {
        List<CompletableFuture<Boolean>> known = new ArrayList<>();
        for (int cx = b.minX() >> 4; cx <= b.maxX() >> 4; cx++)
            for (int cz = b.minZ() >> 4; cz <= b.maxZ() >> 4; cz++) {
                boolean here = cx == c.getPos().x() && cz == c.getPos().z();
                if (!here && Watershed.painted.contains(ChunkPos.pack(cx, cz))) return false;
                LevelChunk o = here ? c : level.getChunkSource().getChunkNow(cx, cz);
                if (o != null) {
                    if (o.getInhabitedTime() > FRESH) return false;
                    continue;
                }
                CollectFields f = new CollectFields(new FieldSelector(LongTag.TYPE, "InhabitedTime"));
                known.add(level.getChunkSource().chunkMap.chunkScanner().scanChunk(new ChunkPos(cx, cz), f)
                    .handle((v, ex) -> ex != null || f.getResult() instanceof CompoundTag t && t.getLongOr("InhabitedTime", 0) > FRESH));
            }
        boolean any = false;
        for (var k : known) any |= k.join();
        return !any;
    }

    /** The pieces of new villages with a lake reaching into this chunk that were placed so: RIGID, houses; TERRAIN_MATCHING, streets; null, either. */
    private static List<PoolElementStructurePiece> pieces(ServerLevel level, LevelChunk c, StructureTemplatePool.Projection how) {
        return pieces(level, c, how, SPILL, true);
    }

    private static List<PoolElementStructurePiece> pieces(ServerLevel level, LevelChunk c, StructureTemplatePool.Projection how, int by, boolean fresh) {
        List<PoolElementStructurePiece> out = new ArrayList<>();
        var known = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        for (var st : level.structureManager().startsForStructure(c.getPos().x(), c.getPos().z(), s -> known.wrapAsHolder(s).is(StructureTags.VILLAGE)))
            if (!fresh || fresh(level, c, st)) for (var pc : st.getPieces())
                // (features are hay bales and trees)
                if (pc instanceof PoolElementStructurePiece e && !(e.getElement() instanceof FeaturePoolElement) && (how == null || e.getElement().getProjection() == how)
                    && e.getBoundingBox().intersects(x0 - by, z0 - by, x0 + 15 + by, z0 + 15 + by)) out.add(e);
        return out;
    }

    /** The houses a lake stands in, of the villages reaching into this chunk; none on land players know. */
    static List<House> houses(ServerLevel level, LevelChunk c) {
        List<House> out = new ArrayList<>();
        if (!Lakes.active() || c.getInhabitedTime() > FRESH) return out;
        for (PoolElementStructurePiece e : pieces(level, c, StructureTemplatePool.Projection.RIGID)) {
            BoundingBox b = e.getBoundingBox();
            if (Math.min(b.getXSpan(), b.getZSpan()) < HOUSE) continue;
            int floor = b.minY() + e.getGroundLevelDelta(), wet = 0, top = Integer.MIN_VALUE;
            for (int x = b.minX(); x <= b.maxX(); x++)
                for (int z = b.minZ(); z <= b.maxZ(); z++) {
                    int w = water(level, x, z);
                    if (w >= floor) wet++;
                    top = Math.max(top, w);
                }
            if (wet >= WET * b.getXSpan() * b.getZSpan()) out.add(new House(b, floor, top));
        }
        return out;
    }

    /** The houses' parts in this chunk as ruins. Returns the blocks changed. */
    static int ruin(ServerLevel level, LevelChunk c, List<House> houses) {
        int changed = 0, x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (House h : houses) {
            for (int x = x0; x < x0 + 16; x++)
                for (int z = z0; z < z0 + 16; z++) {
                    if (h.in(x, z)) changed += column(level, h, x, z, p);
                    if (h.near(x, z, SPILL)) changed += rubble(level, h, x, z, p) + silt(level, h, x, z, p);
                }
            changed += join(level, h, x0, z0, p);
            changed += overgrow(level, h, x0, z0, p);
        }
        return changed;
    }

    /** A column keeps what stands on its floor without a gap, up to where the walls broke off (chests stay with their floor, upstairs ones go). */
    private static int column(ServerLevel level, House h, int x, int z, BlockPos.MutableBlockPos p) {
        int cut = h.cut(x, z), y = h.floor, changed = 0;
        while (y <= h.box.maxY() && soil(level.getBlockState(p.set(x, y, z)))) y++;   // (the slope it is built into)
        boolean gap = false;
        for (; y <= h.box.maxY(); y++) {
            BlockState s = level.getBlockState(p.set(x, y, z));
            if (s.isAir() || s.is(Blocks.WATER)) {
                gap = true;
                continue;
            }
            boolean chest = level.getBlockEntity(p) instanceof RandomizableContainerBlockEntity && !PoiTypes.hasPoi(s);
            BlockState now = gap || y > cut && !chest ? Blocks.AIR.defaultBlockState() : chest ? s : aged(level, s, p, h.water, y == cut);
            gap |= now.isAir();
            changed += set(level, p, s, now);
        }
        // (a tree that grew into the house went with it, so its top does too)
        for (; y <= h.box.maxY() + Lakes.LEAF_REACH; y++) {
            BlockState s = level.getBlockState(p.set(x, y, z));
            if (Lakes.wildLeaves(s)) changed += set(level, p, s, Blocks.AIR.defaultBlockState());
        }
        return changed;
    }

    private static int set(ServerLevel level, BlockPos p, BlockState was, BlockState now) {
        if (now == was) return 0;
        level.setBlock(p, now, 2 | 16 | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        return 1;
    }

    /** 0..1, in clumps two or three blocks across on floors and walls alike. */
    private static float clump(int x, int y, int z, int salt) {
        return Hash.noise(x + y, z + y, 3, salt);
    }

    private static float roll(BlockPos p, int salt) {
        return (Hash.hashInt(p.getX(), p.getY(), p.getZ(), salt) >>> 8) / 16777216f;
    }

    private static Kit kit(BlockState s) {
        return s.is(BlockTags.PLANKS) || s.is(BlockTags.LOGS) || s.is(BlockTags.WOODEN_SLABS) || s.is(BlockTags.WOODEN_STAIRS) ? WOOD
            : s.is(Tags.Blocks.SANDSTONE_BLOCKS) || s.is(Tags.Blocks.SANDSTONE_SLABS) || s.is(Tags.Blocks.SANDSTONE_STAIRS) ? SAND : STONE;
    }

    /**
     * A block after its time in the lake. Only what walls, floors and roofs are made of stays: no beds or workplaces (the villagers
     * on the dry side would claim them), doors, windows, lights, pots or signs. Whatever a wall was built of, patches of it are
     * weathered, more at the waterline and under it; the edge it broke off at (top) is partly slabs.
     */
    private static BlockState aged(ServerLevel level, BlockState s, BlockPos p, int water, boolean top) {
        BlockState air = Blocks.AIR.defaultBlockState();
        boolean full = s.isCollisionShapeFullBlock(level, p), slab = s.getBlock() instanceof SlabBlock, stair = s.getBlock() instanceof StairBlock;
        if (!full && !slab && !stair && !(s.getBlock() instanceof WallBlock) && !(s.is(BlockTags.FENCES) && roll(p, 72) < 0.4f)) return air;
        if (s.hasBlockEntity() || PoiTypes.hasPoi(s) || s.getLightEmission(level, p) > 0 || s.is(BlockTags.WOOL) || s.is(BlockTags.LEAVES)
            || s.is(Tags.Blocks.GLASS_BLOCKS) || s.is(Blocks.HAY_BLOCK)) return air;
        Kit kit = kit(s);
        float r = roll(p, 73);
        if (top && full && r < 0.4f) return kit.slab.defaultBlockState();
        // (noise is mostly near a half: over 0.42 is about two blocks in three, over 0.5 half of them)
        if (clump(p.getX(), p.getY(), p.getZ(), 74) < (p.getY() <= water + 1 ? 0.42f : 0.5f)) return s;
        if (slab) return kit.slab.withPropertiesOf(s);
        if (stair) return kit.stairs.withPropertiesOf(s);
        if (!full) return s.is(Blocks.COBBLESTONE_WALL) ? Blocks.MOSSY_COBBLESTONE_WALL.withPropertiesOf(s) : s;
        if (s.is(BlockTags.LOGS)) return Blocks.SPRUCE_LOG.withPropertiesOf(s);
        if (kit == STONE && r > 0.7f) return (p.getY() <= water + 1 && r > 0.85f ? Blocks.MOSS_BLOCK : Blocks.COBBLESTONE).defaultBlockState();
        return kit.block.defaultBlockState();
    }

    /** A block with a piece out of it. */
    private static BlockState broken(Kit kit, BlockPos p) {
        float r = roll(p, 75);
        return r < 0.6f ? kit.slab.defaultBlockState()
            : kit.stairs.defaultBlockState().setValue(StairBlock.FACING, Direction.from2DDataValue((int) (r * 1000) & 3));
    }

    /** What came down lies in heaps on the floor and round the walls, more where they are low. */
    private static int rubble(ServerLevel level, House h, int x, int z, BlockPos.MutableBlockPos p) {
        boolean in = h.in(x, z);
        int y = h.floor + 1;
        while (y > h.floor - 3 && !level.getBlockState(p.set(x, y - 1, z)).isSolid()) y--;
        BlockState s = level.getBlockState(p.set(x, y, z)), under = level.getBlockState(p.set(x, y - 1, z));
        if (!s.isAir() && !Watershed.clearable(s) && !s.is(Blocks.WATER) || !under.isCollisionShapeFullBlock(level, p) || under.hasBlockEntity()) return 0;
        float many = (in ? 0.5f : 0.25f) * Math.min(1, 2 * Hash.noise(x, z, 3, 76)) * (in && h.cut(x, z) > h.floor + 2 ? 0.7f : 1);
        p.set(x, y, z);
        if (roll(p, 77) >= many) return 0;
        Kit kit = roll(p, 78) < 0.35f ? WOOD : level.getBlockState(p.set(x, h.floor - 1, z)).is(BlockTags.SAND) ? SAND : STONE;
        p.set(x, y, z);
        return set(level, p, s, roll(p, 79) < 0.25f ? (kit == WOOD ? Blocks.GRAVEL : kit.block).defaultBlockState() : broken(kit, p));
    }

    /** The lake's bed in and round a house: mud, gravel and clay over grass, paths and floors laid on the ground. */
    private static int silt(ServerLevel level, House h, int x, int z, BlockPos.MutableBlockPos p) {
        if (water(level, x, z) < h.floor) return 0;
        int y = h.floor + 1;
        while (y > h.floor - 4 && !level.getBlockState(p.set(x, y, z)).isSolid()) y--;
        BlockState s = level.getBlockState(p.set(x, y, z));
        if (y >= h.floor || !s.isCollisionShapeFullBlock(level, p) && !s.is(Blocks.DIRT_PATH) || s.hasBlockEntity()) return 0;
        float n = clump(x, y, z, 80);
        if (!soil(s) && !s.is(Blocks.DIRT_PATH) && n < 0.6f) return 0;
        Block b = n < 0.35f ? Blocks.COARSE_DIRT : n < 0.55f ? Blocks.MUD : n < 0.7f ? Blocks.GRAVEL : Blocks.CLAY;
        return set(level, p, s, b.defaultBlockState());
    }

    /** Over the water: leaves and moss on the broken walls, vines down their sides (within the chunk, so its order doesn't matter). */
    private static int overgrow(ServerLevel level, House h, int x0, int z0, BlockPos.MutableBlockPos p) {
        int changed = 0;
        for (int x = Math.max(x0, h.box.minX() - 1); x <= Math.min(x0 + 15, h.box.maxX() + 1); x++)
            for (int z = Math.max(z0, h.box.minZ() - 1); z <= Math.min(z0 + 15, h.box.maxZ() + 1); z++)
                for (int y = Math.max(h.water, h.floor) + 1; y <= h.box.maxY(); y++) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    if (!s.isAir()) continue;
                    if (h.in(x, z) && level.getBlockState(p.set(x, y - 1, z)).isFaceSturdy(level, p, Direction.UP) && y > h.floor + 1) {
                        float r = roll(p.set(x, y, z), 81);
                        if (r < 0.2f) changed += set(level, p, s, Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true));
                        else if (r < 0.45f) changed += set(level, p, s, Blocks.MOSS_CARPET.defaultBlockState());
                        continue;
                    }
                    if (clump(x, 0, z, 82) < 0.55f) continue;
                    BlockState vine = Blocks.VINE.defaultBlockState();
                    for (Direction d : Direction.Plane.HORIZONTAL) {
                        int nx = x + d.getStepX(), nz = z + d.getStepZ();
                        if (nx >> 4 != x0 >> 4 || nz >> 4 != z0 >> 4 || !h.in(nx, nz)) continue;
                        if (level.getBlockState(p.set(nx, y, nz)).isCollisionShapeFullBlock(level, p)) vine = vine.setValue(VineBlock.getPropertyForFace(d), true);
                    }
                    if (vine != Blocks.VINE.defaultBlockState()) changed += set(level, p.set(x, y, z), s, vine);
                }
        return changed;
    }

    /**
     * Village streets are laid on the highest block, a tree's leaves too, and stay in the air when its trees go: pieces of them
     * with nothing under them, in a chunk with a lake.
     */
    static int lanes(ServerLevel level, LevelChunk c) {
        if (!Lakes.active() || c.getInhabitedTime() > FRESH) return 0;
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ(), changed = 0;
        boolean lake = false;
        for (int i = 0; i < 256 && !lake; i++) lake = water(level, x0 + (i & 15), z0 + (i >> 4)) != Integer.MIN_VALUE;
        if (!lake) return 0;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (PoolElementStructurePiece e : pieces(level, c, StructureTemplatePool.Projection.TERRAIN_MATCHING)) {
            BoundingBox b = e.getBoundingBox();
            for (int x = Math.max(x0, b.minX()); x <= Math.min(x0 + 15, b.maxX()); x++)
                for (int z = Math.max(z0, b.minZ()); z <= Math.min(z0 + 15, b.maxZ()); z++) {
                    int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
                    while (y > level.getMinY() && (level.getBlockState(p.set(x, y, z)).isAir() || level.getBlockState(p).is(BlockTags.LEAVES))) y--;
                    BlockState s = level.getBlockState(p.set(x, y, z)), under = level.getBlockState(p.set(x, y - 1, z));
                    if (!s.is(Blocks.DIRT_PATH) && !s.is(Blocks.GRAVEL) && !s.is(Blocks.COBBLESTONE) && !s.is(BlockTags.PLANKS)) continue;
                    if (under.isAir() || under.is(BlockTags.LEAVES)) changed += set(level, p.set(x, y, z), s, Blocks.AIR.defaultBlockState());
                }
        }
        return changed;
    }

    static boolean soil(BlockState s) {
        return s.is(BlockTags.DIRT) || s.is(Blocks.GRASS_BLOCK) || s.is(BlockTags.SAND) || s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY);
    }

    /** Fences, walls, panes and stairs of a house let go of what is gone, here and just over the chunk's border. */
    private static int join(ServerLevel level, House h, int x0, int z0, BlockPos.MutableBlockPos p) {
        int changed = 0;
        for (int x = Math.max(x0 - 1, h.box.minX()); x <= Math.min(x0 + 16, h.box.maxX()); x++)
            for (int z = Math.max(z0 - 1, h.box.minZ()); z <= Math.min(z0 + 16, h.box.maxZ()); z++) {
                boolean near = Watershed.loaded(level, p.set(x, 0, z));
                for (Direction d : Direction.Plane.HORIZONTAL) near &= Watershed.loaded(level, p.set(x + d.getStepX(), 0, z + d.getStepZ()));
                if (!near) continue;
                for (int y = h.floor; y <= h.box.maxY(); y++) {
                    BlockState s = level.getBlockState(p.set(x, y, z));
                    if (!(s.getBlock() instanceof CrossCollisionBlock || s.getBlock() instanceof WallBlock
                        || s.getBlock() instanceof StairBlock)) continue;
                    BlockState now = Block.updateFromNeighbourShapes(s, level, p);
                    if (now == s) continue;
                    level.setBlock(p, now, 2 | 16);
                    changed++;
                }
            }
        return changed;
    }

    /** The people of a village chunk just painted, now or once they are loaded. */
    static void people(ServerLevel level, LevelChunk c, List<House> houses) {
        if (!Lakes.active() || c.getInhabitedTime() > FRESH || pieces(level, c, null).isEmpty()) return;
        long key = c.getPos().pack();
        if (level.areEntitiesLoaded(key)) empty(level, c, houses);
        else waiting.add(key);
    }

    static void tick(ServerLevel level) {
        if (waiting.isEmpty() || level.getServer().getTickCount() % 10 != 0) return;
        waiting.removeIf(key -> {
            LevelChunk c = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (c == null || !level.areEntitiesLoaded(key)) return false;
            try {
                empty(level, c, houses(level, c));
            } catch (RuntimeException | StackOverflowError | LinkageError ex) {
                Watershed.tickFailed("a village's people", key, ex);
            }
            return true;
        });
    }

    /** Villagers, zombie villagers and iron golems that stand in a lake or a ruin: gone, but for those someone named, traded with or built. */
    private static void empty(ServerLevel level, LevelChunk c, List<House> houses) {
        int x0 = c.getPos().getMinBlockX(), z0 = c.getPos().getMinBlockZ(), n = 0;
        for (Mob m : level.getEntitiesOfClass(Mob.class, new AABB(x0, level.getMinY(), z0, x0 + 16, level.getMaxY() + 1, z0 + 16), Ruins::nobodys)) {
            BlockPos at = m.blockPosition();
            if (at.getX() >> 4 != c.getPos().x() || at.getZ() >> 4 != c.getPos().z()) continue;
            // (in the lake, not in a cave under it)
            boolean gone = water(level, at.getX(), at.getZ()) >= at.getY() && at.getY() > Lakes.hy.lakes[Lakes.lakeAt(at.getX(), at.getZ())].bed() - 2;
            for (House h : houses) gone |= h.in(at.getX(), at.getZ()) && at.getY() >= h.floor - 1 && at.getY() <= h.box.maxY() + 1;
            if (!gone) continue;
            if (m instanceof Villager v)   // (a bed or workplace on the dry side is free again)
                for (var claim : List.of(MemoryModuleType.HOME, MemoryModuleType.JOB_SITE, MemoryModuleType.POTENTIAL_JOB_SITE, MemoryModuleType.MEETING_POINT)) v.releasePoi(claim);
            m.discard();
            n++;
        }
        if (n > 0) Watershed.LOG.info("Watershed: chunk {}: {} residents of a village in a lake left out", c.getPos(), n);
    }

    private static boolean nobodys(Mob m) {
        if (m.hasCustomName() || m.isLeashed() || m.isPassenger() || m.isVehicle()) return false;
        return m instanceof Villager v && v.getVillagerXp() == 0 || m instanceof ZombieVillager z && !z.isConverting() && z.getVillagerXp() == 0
            || m instanceof IronGolem g && !g.isPlayerCreated();
    }
}
