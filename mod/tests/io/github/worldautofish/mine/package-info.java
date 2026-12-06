/**
 * The offline mine simulator and benchmark for the F7 coal miner.
 *
 * <ul>
 *   <li>{@link io.github.worldautofish.mine.MineSim}: the deterministic tick loop (vanilla-like
 *   walking, rotation as the miner sets it, MultiPlayerGameMode block breaking with one fixed
 *   pickaxe, server events), implementing the mod's MineWorld / MineBody / MineActions.</li>
 *   <li>{@link io.github.worldautofish.mine.SimWorld}: the voxel world (a real BlockGetter and a
 *   WalkPath.Ground), with work counters (block reads, raycasts, ground checks).</li>
 *   <li>{@link io.github.worldautofish.mine.MineScenarios}: the seeded layouts (a) to (g).</li>
 *   <li>{@link io.github.worldautofish.mine.Miner}: the controllers under test, BASELINE (the
 *   1.14.3 miner, frozen in LegacyMiner, LegacyPlanner, LegacyWalkPath and LegacyPathSteering:
 *   never change those) and CURRENT (the mod's CoalMiner).</li>
 *   <li>{@link io.github.worldautofish.mine.MineBench}: prints the comparison table.</li>
 *   <li>{@link io.github.worldautofish.mine.MineTests}: the checks build.sh runs; add "the new
 *   miner beats the baseline" requirements in its improvementTargets.</li>
 * </ul>
 */
package io.github.worldautofish.mine;
