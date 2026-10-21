package org.erisia.watershed.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.SpriteSet;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.util.RandomSource;

/**
 * A bit blown by the wind (a leaf, dust, a snow flake): it eases towards the wind where it is (WindFx.windAt, with
 * gusts), tumbles, sinks slowly, and fades out at the end of its life or when it lands.
 */
public final class GustParticle extends SingleQuadParticle {
    final float sink;
    final float spin;
    final double lift;

    GustParticle(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite, float size, float sink, int life) {
        super(level, x, y, z, sprite);
        this.quadSize = size;
        this.setSize(size, size);
        this.sink = sink;
        this.lifetime = life;
        this.gravity = 0;
        this.friction = 1;
        this.spin = (this.random.nextFloat() - 0.5f) * 0.5f;
        this.lift = this.random.nextFloat() * 6.283;
        double[] w = WindFx.windAt(x, z);
        this.xd = w[0];
        this.zd = w[1];
        this.yd = 0;
    }

    @Override
    protected SingleQuadParticle.Layer getLayer() {
        return SingleQuadParticle.Layer.TRANSLUCENT;
    }

    @Override
    public void tick() {
        this.xo = this.x;
        this.yo = this.y;
        this.zo = this.z;
        if (this.age++ >= this.lifetime) {
            this.remove();
            return;
        }
        if (!org.erisia.watershed.StasisCompat.running(this.level, net.minecraft.core.BlockPos.containing(this.x, this.y, this.z))) {
            this.remove();   // (blown into stopped land: gone, not hanging there)
            return;
        }
        double[] w = WindFx.windAt(this.x, this.z);
        this.xd += (w[0] - this.xd) * 0.12;
        this.zd += (w[1] - this.zd) * 0.12;
        // a little bobbing in the gusts, sinking slowly
        this.yd = -this.sink + 0.02 * Math.sin(this.age * 0.25 + this.lift) * Math.min(1, Math.hypot(w[0], w[1]) * 3);
        this.oRoll = this.roll;
        this.roll += this.spin;
        this.move(this.xd, this.yd, this.zd);
        if (this.onGround) this.lifetime = Math.min(this.lifetime, this.age + 10);
        float left = this.lifetime - this.age;
        this.alpha = Math.min(1f, Math.min(this.age / 6f, left / 12f));
    }

    public record Provider(SpriteSet sprites, float size, float sink, int life) implements ParticleProvider<SimpleParticleType> {
        @Override
        public Particle createParticle(SimpleParticleType type, ClientLevel level, double x, double y, double z, double xa, double ya, double za,
                                       RandomSource random) {
            return new GustParticle(level, x, y, z, sprites.get(random), size * (0.7f + 0.6f * random.nextFloat()), sink, life + random.nextInt(life / 2));
        }
    }
}
