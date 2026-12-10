package dev.ruikoto.gtnhmonitor.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.ruikoto.gtnhmonitor.bootstrap.MachineTeleport.Landing;
import dev.ruikoto.gtnhmonitor.bootstrap.MachineTeleport.SupportInfo;
import dev.ruikoto.gtnhmonitor.bootstrap.MachineTeleport.SupportKind;
import dev.ruikoto.gtnhmonitor.bootstrap.MachineTeleport.WorldProbe;

class MachineTeleportTest {

    @Test
    void avoidsHollowElectricBlastFurnaceInteriorAndPrefersFrontWalkway() {
        FakeWorld world = new FakeWorld(false);
        // 室内地面 y = 63，厂房通道覆盖 x∈[-6..6], z∈[-6..6]
        world.fillSolid(-6, 63, -6, 6, 63, 6, Cell.SOLID);
        // 电力高炉 3x3x4 位于 x∈[-1..1], y∈[64..67], z∈[0..2]，控制器在 (0, 64, 0) 朝北 (frontZ = -1)
        world.fillSolid(-1, 64, 0, 1, 64, 2, Cell.TILE_ENTITY_SOLID);
        world.fillSolid(-1, 65, 0, 1, 66, 2, Cell.TILE_ENTITY_SOLID);
        world.fillSolid(-1, 67, 0, 1, 67, 2, Cell.TILE_ENTITY_SOLID);
        // 挖出高炉中心 1x2 中空腔体 (0, 65, 1) 与 (0, 66, 1)
        world.set(0, 65, 1, Cell.AIR);
        world.set(0, 66, 1, Cell.AIR);

        Landing landing = MachineTeleport.findLanding(world, 0, 0, 64, 0, 0, -1);
        assertNotNull(landing);
        // 必须落在控制器正前方地面 (0, 64, -1)，而不是高炉中空内部 (0, 65, 1)
        assertEquals(0.5, landing.x);
        assertEquals(64.0, landing.y);
        assertEquals(-0.5, landing.z);
        // 玩家在 z = -0.5 面向位于 z = +0.5 的机器，yaw 应接近 0°（正南 +Z）
        assertEquals(0.0f, landing.yaw, 0.5f);
    }

    @Test
    void rejectsTrappedHollowMultiblockCavityWhenNoOutsideFloorExists() {
        FakeWorld world = new FakeWorld(false);
        // 地下 5x5x5 密封多方块结构（内部 3x3x2 中空），顶部与四周均为实心岩壁，没有任何外部落脚点
        world.fillSolid(-2, 63, -2, 2, 69, 2, Cell.TILE_ENTITY_SOLID);
        world.fillSolid(-1, 64, -1, 1, 65, 1, Cell.AIR);

        // 3x3 中空内部共 9 格且无出路，连通性检测与落点搜索均必须拒绝
        assertTrue(!MachineTeleport.isOpenWalkableArea(world, 0, 64, 0));
        Landing landing = MachineTeleport.findLanding(world, 0, 0, 64, -2, 0, -1);
        assertNull(landing);
    }

    @Test
    void rejectsOpenTopOneByOneChimneyEvenUnderSky() {
        FakeWorld world = new FakeWorld(true);
        // 高壁无顶盖的 3x3 线圈烟囱（壁高超过搜索高度），中心 (0, 64..65, 1) 可直视天空但四面被线圈围死
        world.fillSolid(-1, 63, 0, 1, 63, 2, Cell.SOLID);
        world.fillSolid(-1, 64, 0, 1, 70, 2, Cell.TILE_ENTITY_SOLID);
        world.fillSolid(0, 64, 1, 0, 70, 1, Cell.AIR);

        assertTrue(!MachineTeleport.isOpenWalkableArea(world, 0, 64, 1));
        Landing landing = MachineTeleport.findLanding(world, 0, 0, 64, 0, 0, -1);
        assertNull(landing);
    }

    @Test
    void rejectsOpenTopAndGlassRoofThreeByThreeMultiblockCavities() {
        // 露天 3x3 中空腔体（普通非 TE 外壳底座），无外部地面
        FakeWorld openTop = new FakeWorld(true);
        openTop.fillSolid(-2, 63, -2, 2, 63, 2, Cell.SOLID);
        openTop.fillSolid(-2, 64, -2, 2, 70, 2, Cell.SOLID);
        openTop.fillSolid(-1, 64, -1, 1, 70, 1, Cell.AIR);
        assertTrue(!MachineTeleport.isOpenWalkableArea(openTop, 0, 64, 0));
        assertNull(MachineTeleport.findLanding(openTop, 0, 0, 64, -2, 0, -1));

        // 硼硅玻璃顶盖的 3x3 腔体，虽透光但头顶有实体阻挡，同样必须拒绝
        FakeWorld glassTop = new FakeWorld(true);
        glassTop.fillSolid(-2, 63, -2, 2, 63, 2, Cell.SOLID);
        glassTop.fillSolid(-2, 64, -2, 2, 67, 2, Cell.SOLID);
        glassTop.fillSolid(-1, 64, -1, 1, 66, 1, Cell.AIR);
        glassTop.fillSolid(-1, 67, -1, 1, 67, 1, Cell.GLASS);
        glassTop.fillSolid(-2, 68, -2, 2, 70, 2, Cell.SOLID);
        assertTrue(!MachineTeleport.isOpenWalkableArea(glassTop, 0, 64, 0));
        assertNull(MachineTeleport.findLanding(glassTop, 0, 0, 64, -2, 0, -1));
    }

    @Test
    void acceptsFiveByFiveCleanroomWithDoorAndSupportsLowerHalfSlabFloor() {
        FakeWorld world = new FakeWorld(false);
        // 外部厂房下半砖地面 y = 63（顶面 63.5）
        world.fillSolid(-6, 63, -6, 6, 63, 6, Cell.LOWER_SLAB);
        // 5x5x5 洁净室围墙与顶盖（内部 3x3 = 9 格），南面 (0, 64..65, 2) 设门连通外部厂房
        world.fillSolid(-2, 64, -2, 2, 67, 2, Cell.SOLID);
        world.fillSolid(-1, 64, -1, 1, 66, 1, Cell.AIR);
        world.set(0, 64, 2, Cell.DOOR);
        world.set(0, 65, 2, Cell.DOOR);
        // 洁净室内部机器位于 (0, 64, -1) 朝南 (+Z)
        world.set(0, 64, -1, Cell.TILE_ENTITY_SOLID);

        Landing landing = MachineTeleport.findLanding(world, 0, 0, 64, -1, 0, 1);
        assertNotNull(landing);
        // 应成功落在洁净室内机器正前方下半砖 (0, 63.5, 0)，而非被误拒或卡进门方块 (0, *, 2)
        assertEquals(0.5, landing.x);
        assertEquals(63.5, landing.y);
        assertEquals(0.5, landing.z);
    }

    @Test
    void acceptsFloatingPlatformInOpenSkySuchAsEndFixture() {
        FakeWorld world = new FakeWorld(true);
        world.set(8, 220, 8, Cell.TILE_ENTITY_SOLID);
        world.set(10, 219, 8, Cell.SOLID);

        Landing landing = MachineTeleport.findLanding(world, 1, 8, 220, 8, 0, 0);
        assertNotNull(landing);
        assertEquals(10.5, landing.x);
        assertEquals(220.0, landing.y);
        assertEquals(8.5, landing.z);
        // 玩家在 x = 10.5 面向位于 x = 8.5 的机器，应朝正西 +90°
        assertEquals(90.0f, landing.yaw, 0.5f);
    }

    @Test
    void rejectsCablesPipesAndPrefersSolidFloorOverAdjacentMachineTop() {
        FakeWorld world = new FakeWorld(false);
        world.fillSolid(-6, 63, -6, 6, 63, 6, Cell.SOLID);
        // 一排机器在 z = 0，控制器在 (0, 64, 0) 朝南 (+Z)
        world.set(-1, 64, 0, Cell.TILE_ENTITY_SOLID);
        world.set(0, 64, 0, Cell.TILE_ENTITY_SOLID);
        world.set(1, 64, 0, Cell.TILE_ENTITY_SOLID);
        // 机器正前方 (0, 64, 1) 有一根线缆/管道方块实体，不可站入其中也不可踩在半高线缆上
        world.set(0, 64, 1, Cell.NON_SOLID_TE);

        Landing landing = MachineTeleport.findLanding(world, 0, 0, 64, 0, 0, 1);
        assertNotNull(landing);
        // 绝不卡进线缆 (0, 64, 1) 或落到相邻机器顶面 (y=65)，应落在前方侧邻地面 y=64
        assertEquals(64.0, landing.y);
        assertTrue(landing.z > 0.5, "should stay in front of the machine rather than behind");
        assertTrue(Math.abs(landing.x - 0.5) > 0.1 || Math.abs(landing.z - 1.5) > 0.1, "must not land inside cable cell");
    }

    private enum Cell {
        AIR,
        SOLID,
        LOWER_SLAB,
        GLASS,
        DOOR,
        TILE_ENTITY_SOLID,
        NON_SOLID_TE
    }

    private static final class FakeWorld implements WorldProbe {
        private final boolean openSky;
        private final Map<String, Cell> cells = new HashMap<>();

        FakeWorld(boolean openSky) {
            this.openSky = openSky;
        }

        void set(int x, int y, int z, Cell cell) {
            if (cell == Cell.AIR) cells.remove(key(x, y, z));
            else cells.put(key(x, y, z), cell);
        }

        void fillSolid(int x1, int y1, int z1, int x2, int y2, int z2, Cell cell) {
            for (int x = x1; x <= x2; x++) {
                for (int y = y1; y <= y2; y++) {
                    for (int z = z1; z <= z2; z++) {
                        set(x, y, z, cell);
                    }
                }
            }
        }

        private Cell get(int x, int y, int z) {
            return cells.getOrDefault(key(x, y, z), Cell.AIR);
        }

        private static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }

        @Override
        public int maxHeight() {
            return 256;
        }

        @Override
        public boolean chunksLoaded(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            return true;
        }

        @Override
        public boolean isPassableCell(int x, int y, int z) {
            return get(x, y, z) == Cell.AIR;
        }

        @Override
        public boolean isTraversableCell(int x, int y, int z) {
            Cell cell = get(x, y, z);
            return cell == Cell.AIR || cell == Cell.DOOR;
        }

        @Override
        public boolean hasClearPlayerBox(int x, double feetY, int z) {
            int baseY = (int) Math.floor(feetY + 0.501);
            return isPassableCell(x, baseY, z) && isPassableCell(x, baseY + 1, z);
        }

        @Override
        public SupportInfo supportInfo(int x, int y, int z) {
            Cell cell = get(x, y, z);
            if (cell == Cell.SOLID) return new SupportInfo(SupportKind.SOLID_FLOOR, y + 1.0);
            if (cell == Cell.LOWER_SLAB) return new SupportInfo(SupportKind.SOLID_FLOOR, y + 0.5);
            if (cell == Cell.TILE_ENTITY_SOLID) return new SupportInfo(SupportKind.TILE_ENTITY_SOLID, y + 1.0);
            return SupportInfo.NONE;
        }

        @Override
        public boolean hasClearSkyAbove(int x, int y, int z) {
            if (!openSky) return false;
            for (int yy = y + 1; yy < 256; yy++) {
                if (get(x, yy, z) != Cell.AIR) return false;
            }
            return true;
        }
    }
}
