package org.erisia.watershed;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import mods.eln.reservoir.Basin;
import mods.eln.reservoir.Reservoir;
import mods.eln.reservoir.ReservoirData;
import mods.eln.reservoir.ReservoirWater;
import mods.eln.reservoir.Reservoirs;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.erisia.watershed.core.Cells;
import org.erisia.watershed.core.Hydro;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The living lakes as EA reservoirs (Baughn 2026-10-24; notes/hydro/RESERVOIR-PLAN-2.md): one water reservoir per lake
 * of hydro.bin, whose surface follows the lake's stage (LakeSim), so the whole surface moves together in eighths of a
 * block; EA's sweeper writes the cells. Buckets and pumps take from the reservoir, and that is taken from the lake's
 * storage too. The basin: a chunk's lake columns from the spill's block down to the ground (through drowned
 * structures down to the bed), read the first time the chunk is swept, after Watershed has painted it.
 */
final class LakeReservoirs {
    private LakeReservoirs() {
    }

    static final String TYPE = "watershed:lake";
    /** Per lake: its reservoir (null: none yet). */
    static Reservoir[] res;
    /** Per lake: its 4x4 cells per chunk (for the estimate), and in all. */
    static Long2ObjectOpenHashMap<Int2IntOpenHashMap> cellsInChunk;
    static int[] cellsTotal;
    /** Takes and gives by buckets and pumps (lake, m3), applied to the storage by the lake worker. */
    static final ConcurrentLinkedQueue<double[]> moved = new ConcurrentLinkedQueue<>();

    static void register() {
        Reservoirs.registerBasin(TYPE, (level, spec) -> new LakeBasin(spec.getIntOr("lake", -1)));
        Reservoirs.listen((level, r, mB) -> {
            Reservoir[] rs = res;
            if (rs == null) return;
            for (int l = 0; l < rs.length; l++)
                if (rs[l] == r) {
                    moved.add(new double[]{l, mB / 1000.0});
                    return;
                }
        });
    }

    /** hydro.bin's identity: its reservoirs are keyed by it, and dropped when it changes (a recompute). */
    static String stamp(Hydro h) {
        long x = h.lakes.length * 31L + h.cellKeys.length;
        for (int i = 0; i < Math.min(64, h.lakes.length); i++) x = x * 1000003 + Float.floatToIntBits(h.lakes[i].spill());
        return Long.toHexString(x);
    }

    /** First tick with a level: the per-chunk counts, and a reservoir for each lake that has none. */
    static void init(ServerLevel level, Hydro h, double[] stage) {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> m = new Long2ObjectOpenHashMap<>();
        int[] tot = new int[h.lakes.length];
        for (int k = 0; k < h.cellKeys.length; k++) {
            int cx = (int) (h.cellKeys[k] >> 32), cz = (int) h.cellKeys[k];
            int bx = cx * Cells.CELL - h.half, bz = cz * Cells.CELL - h.half;
            m.computeIfAbsent(ChunkPos.pack(bx >> 4, bz >> 4), q -> new Int2IntOpenHashMap()).addTo(h.cellLake[k], 1);
            tot[h.cellLake[k]]++;
        }
        cellsInChunk = m;
        cellsTotal = tot;
        String st = "v2-" + stamp(h), prefix = "watershed:" + st + "/";
        ReservoirData data = ReservoirData.get(level);
        int dropped = data.removeKeyed(k -> k.startsWith("watershed:") && !k.startsWith(prefix));
        Reservoir[] rs = new Reservoir[h.lakes.length];
        int made = 0;
        for (int l = 0; l < h.lakes.length; l++) {
            Reservoir r = data.byKey(prefix + l);
            if (r == null) {
                Hydro.Lake lk = h.lakes[l];
                // (up to the spill's block: water above it runs off; with the block over it too the reservoir held a
                // layer more than the lake, and its surface sat half a block under the lake's stage)
                int minY = (int) Math.floor(lk.bed()), maxY = (int) Math.floor(lk.spill());
                int[] area = new int[Math.max(1, maxY - minY + 1)];
                for (int y = minY; y <= maxY; y++) area[y - minY] = (int) Math.round(lk.areaAt(y + 0.5));
                CompoundTag spec = new CompoundTag();
                spec.putInt("lake", l);
                r = data.create(level, prefix + l, ReservoirWater.KIND, TYPE, spec, minY, area, 0);
                Reservoirs.setAmount(level, r, r.volumeAt((int) Math.round(stage[l] * 8)));
                made++;
            }
            rs[l] = r;
        }
        res = rs;
        Watershed.LOG.info("Watershed: lakes as EA reservoirs: {} made, {} kept, {} from an older compute dropped", made, h.lakes.length - made, dropped);
    }

    /**
     * The lake's stage as its reservoir's surface: the amount that fills the reservoir's own cells to that stage (its
     * cells are the real ground; the simulation's table is per 4x4 cell, so the same storage stood a block lower).
     * Hysteresis: only when the surface is 2/8 or more off (a lake near its equilibrium would rebuild its chunks every
     * sweep).
     */
    static void follow(ServerLevel level, int l, double stage) {
        Reservoir r = res == null ? null : res[l];
        if (r == null) return;
        int want = (int) Math.round(stage * 8);
        if (Math.abs(r.surface() - want) >= 2 || stage <= Lakes.hy.lakes[l].bed() && r.amount() > 0)
            Reservoirs.setAmount(level, r, stage <= Lakes.hy.lakes[l].bed() ? 0 : r.volumeAt(want));
    }

    /** A lake's cavity, per chunk (EA's Basin). */
    record LakeBasin(int lake) implements Basin {
        @Override
        public long[] chunks() {
            return Lakes.chunks == null || lake < 0 || lake >= Lakes.chunks.length ? new long[0] : Lakes.chunks[lake];
        }

        @Override
        public void cells(ServerLevel level, LevelChunk chunk, short[] bottom, short[] top) {
            Hydro h = Lakes.hy;
            if (h == null || lake < 0) return;
            long key = chunk.getPos().pack();
            // painted first: trees out, structures drowned (their doors, lights), so the cells are read from the lake's ground
            // (a chunk whose paint failed, now or before: left alone, so the same lookups don't run again outside the catch)
            if (PaintAll.failedKeys.contains(key)) return;
            if (!Watershed.painted.contains(key) && Watershed.network != null && !Watershed.safePaint(level, chunk)) return;
            Hydro.Lake lk = h.lakes[lake];
            int ceil = (int) Math.floor(lk.spill()), floor = (int) Math.floor(lk.bed()) - 2;
            var boxes = Watershed.structureBoxes(level, chunk);
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
            for (int x = x0; x < x0 + 16; x++)
                for (int z = z0; z < z0 + 16; z++) {
                    if (Lakes.lakeAt(x, z) != lake || Watershed.network.excluded(x + 0.5, z + 0.5)) continue;
                    boolean drown = Watershed.inStructure(boxes, x, ceil, z);
                    int y = ceil;
                    for (; y > floor; y--) {
                        BlockState s = chunk.getBlockState(p.set(x, y, z));
                        if (Lakes.lakeContent(s) || s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED)
                            || s.is(ReservoirWater.BLOCK.get()) || drown) continue;
                        break;
                    }
                    if (y + 1 > ceil) continue;
                    int k = (x & 15) * 16 + (z & 15);
                    bottom[k] = (short) (y + 1);
                    top[k] = (short) (ceil + 1);
                }
        }

        @Override
        public int[] estimate(int cx, int cz, int minY, int height) {
            Hydro h = Lakes.hy;
            if (h == null || cellsInChunk == null || lake < 0) return null;
            Int2IntOpenHashMap m = cellsInChunk.get(ChunkPos.pack(cx, cz));
            int here = m == null ? 0 : m.get(lake), all = cellsTotal[lake];
            if (here == 0 || all == 0) return null;
            Hydro.Lake lk = h.lakes[lake];
            int[] out = new int[height];
            for (int k = 0; k < height; k++) {
                int y = minY + k;
                if (y < (int) Math.floor(lk.bed()) || y > (int) Math.floor(lk.spill())) continue;
                out[k] = (int) Math.round(lk.areaAt(y + 0.5) * here / all);
            }
            return out;
        }
    }
}
