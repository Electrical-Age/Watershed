# REVIEW.md: what a pre-push review checks in Watershed

Read by the reviewer before a change is enqueued (merge queue). The first question: does the change add a second way
to do something that already exists? Use the canonical pieces below; extend one, or say in the commit why not.
Kept current by the weekly consolidation (first: 2027-01-02).

## Canonical helpers

| Need | Use | Not |
|---|---|---|
| A hash of a column or a block, smooth noise | `core/Hash`: `hash(x, z, salt)`, `hash(x, y, z, salt)` (0..1), `hashInt`, `noise(x, z, scale, salt)`; free of Minecraft, for core, server and client | an XOR hash, a private noise (`core/Tracer` keeps two of its own in double, `noise` and `wobble`: changing them moves every stream at the next compute) |
| A value between the points of a coarse grid | `core/Bilinear.at(cell, n, fx, fz)` (edges held) | the four-point sum again (but for `Tracer.wobble`) |
| The point of a stream's line nearest to a column | `core/Lines.along`, `Network.Segment.distance`; take the differences in the precision the caller had | the clamp of the dot product again |
| Does a segment have a bed, and which columns are its | `Segment.hasBed()`, `Segment.reach()`; a column's `Shaper.bedAt` | `width < 0 \|\| isNaN(y)`, `max(0.75, width / 2)` |
| Where a column's bed was painted, and what it is cut into | `Shaper.bedLevel`, `Shaper.bedGround` | a search of its own, `rocky \|\| SNOW \|\| ICE` |
| The client's water faces | `client/WaterQuads` | the colour or the sprite set-up again |
| Structures a chunk's water keeps out of | `Watershed.structureBoxes`; villages' houses `Ruins.boxes` | a loop over `startsForStructure` |
| Was this block placed by somebody | `placed.contains(p) \|\| !DamLand.natural(state)`: the dams' list (`Data.placed`) holds only natural-looking blocks near streams | the list alone, or `naturalBlock` alone |

## Invariants

- **The painter and the dams agree on which columns are a stream's**: both go by `Shaper.bedAt`'s rule (`DamLand` applies it to a whole window at once).
- **A dam's water is undone exactly.** Every block the water replaces goes through the ledger (`Dams.write`) with what was there before, and into the journal;
  read land through `Dams.was` / `DamLand.state`, never the level alone, or the dams' own water is taken for the land.
- **Water the dams made from nothing drops nothing** (`Dams.made`).
- **Dams plan only on land that is loaded, painted and in running time** (`DamLand.known`); otherwise they wait. Ask `Watershed.loaded` before reading a neighbouring block.

- **The merge queue runs only unit tests here**: a change to painting, beds or dams also needs the GameTests (src/gameTest) run by hand.
- **Generated land must not move by accident.** A new hash, salt or rounding in the network, beds or ponds shifts what is
  painted next beside what is painted already.
