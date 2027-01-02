# REVIEW.md: what a pre-push review checks in Watershed

Read by the reviewer before a change is enqueued (merge queue). The first question: does the change add a second way
to do something that already exists? Use the canonical pieces below; extend one, or say in the commit why not.
Kept current by the weekly consolidation (first: 2027-01-02).

## Canonical helpers

| Need | Use | Not |
|---|---|---|
| A hash of a column or a block, smooth noise | `core/Hash`: `hash(x, z, salt)`, `hash(x, y, z, salt)` (0..1), `hashInt`, `noise(x, z, scale, salt)`; free of Minecraft, for core, server and client | an XOR hash, a private noise (`core/Tracer` keeps two of its own in double, `noise` and `wobble`: changing them moves every stream at the next compute) |
| A value between the points of a coarse grid | `core/Bilinear.at(cell, n, fx, fz)` (edges held) | the four-point sum again (but for `Tracer.wobble`) |
| Structures a chunk's water keeps out of | `Watershed.structureBoxes`; villages' houses `Ruins.boxes` | a loop over `startsForStructure` |
| Was this block placed by somebody | `placed.contains(p) \|\| !DamLand.natural(state)`: the dams' list (`Data.placed`) holds only natural-looking blocks near streams | the list alone, or `naturalBlock` alone |

## Invariants

- **The merge queue runs only unit tests here**: a change to painting, beds or dams also needs the GameTests (src/gameTest) run by hand.
- **Generated land must not move by accident.** A new hash, salt or rounding in the network, beds or ponds shifts what is
  painted next beside what is painted already.
