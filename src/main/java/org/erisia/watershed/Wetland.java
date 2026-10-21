package org.erisia.watershed;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Wetland (Baughn 2026-10-21: flat, undrained ground with a small catchment is marsh, with small carved ponds, lily pads
 * and reeds): in the network's marsh cells, ponds one block deep where a smooth noise is high (patches of 2-6 blocks),
 * some with lily pads; round them mud, reeds (sugar cane) and tall grass. Deterministic per column, so chunk seams match.
 */
final class Wetland {
    private Wetland() {
    }

    static float hash(int x, int z, int salt) {
        int h = x * 0x27d4eb2d ^ z * 0x165667b1 ^ salt * 0x61c88647;
        h ^= h >>> 15;
        h *= 0x2c1b3c6d;
        h ^= h >>> 12;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    /** Smooth value noise, features ~4 blocks. */
    static float noise(int x, int z) {
        float fx = x / 4f, fz = z / 4f;
        int ix = (int) Math.floor(fx), iz = (int) Math.floor(fz);
        float u = fx - ix, v = fz - iz;
        u = u * u * (3 - 2 * u);
        v = v * v * (3 - 2 * v);
        float a = hash(ix, iz, 7), b = hash(ix + 1, iz, 7), c = hash(ix, iz + 1, 7), d = hash(ix + 1, iz + 1, 7);
        return (a + (b - a) * u) + ((c + (d - c) * u) - (a + (b - a) * u)) * v;
    }

    static boolean pond(int x, int z) {
        return noise(x, z) > 0.64f;
    }

    static boolean groundLike(BlockState s) {
        return s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.DIRT) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.PODZOL) || s.is(Blocks.MUD)
            || s.is(Blocks.SAND) || s.is(Blocks.ROOTED_DIRT);
    }

    /** One column of wetland at ground y; returns blocks changed. */
    static int paint(ServerLevel level, int x, int y, int z) {
        BlockPos g = new BlockPos(x, y, z);
        BlockState ground = level.getBlockState(g);
        if (!groundLike(ground)) return 0;
        BlockPos above = g.above();
        BlockState up = level.getBlockState(above);
        if (!up.isAir() && !Watershed.clearable(up)) return 0;
        int n = 0;
        if (pond(x, z) && Watershed.contained(level, x, y, z)) {   // (a pond at a terrace's edge poured over it: AdventurAgent)
            level.setBlock(g, Blocks.WATER.defaultBlockState(), 2 | 16);
            n++;
            if (!up.isAir()) level.setBlock(above, Blocks.AIR.defaultBlockState(), 2 | 16);
            if (hash(x, z, 11) < 0.12f) level.setBlock(above, Blocks.LILY_PAD.defaultBlockState(), 2 | 16);
            return n;
        }
        boolean shore = pond(x + 1, z) || pond(x - 1, z) || pond(x, z + 1) || pond(x, z - 1);
        float r = hash(x, z, 13);
        if (shore) {
            if (r < 0.30f) {
                level.setBlock(g, Blocks.MUD.defaultBlockState(), 2 | 16);
                n++;
            } else if (r < 0.55f && up.isAir()) {   // reeds: sugar cane on its own ground, 1-3 tall
                int h = 1 + (int) (hash(x, z, 17) * 3);
                for (int i = 1; i <= h; i++) {
                    BlockPos p = g.above(i);
                    if (!level.getBlockState(p).isAir()) break;
                    level.setBlock(p, Blocks.SUGAR_CANE.defaultBlockState(), 2 | 16);
                    n++;
                }
            } else if (r < 0.8f && up.isAir() && ground.is(Blocks.GRASS_BLOCK)) {
                level.setBlock(above, (hash(x, z, 19) < 0.3f ? Blocks.FERN : Blocks.SHORT_GRASS).defaultBlockState(), 2 | 16);
                n++;
            }
        } else if (noise(x + 913, z - 377) > 0.7f && ground.is(Blocks.GRASS_BLOCK)) {   // (wet ground: patches of mud)
            level.setBlock(g, Blocks.MUD.defaultBlockState(), 2 | 16);
            n++;
        }
        return n;
    }
}
