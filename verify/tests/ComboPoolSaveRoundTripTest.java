package combine.dbg;

import arc.Core;
import arc.backend.headless.HeadlessApplication;
import arc.util.Log;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.core.Logic;
import mindustry.core.NetClient;
import mindustry.core.NetServer;
import mindustry.game.Gamemode;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.io.SaveIO;
import mindustry.maps.Map;
import mindustry.mod.Mod;
import mindustry.net.Net;
import mindustry.ui.Fonts;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.modules.ItemModule;
import mindustry.world.modules.LiquidModule;

/**
 * 组合体存读档不能把共享池按成员数均分：
 * 存档时每台成员各写一份完整池子，读档窗口内只能去重为一份原库存。
 */
public class ComboPoolSaveRoundTripTest {
  static String dataDir = ".";
  static int pass, fail;

  public static void main(String[] args) {
    if (args.length > 0)
      dataDir = args[0];
    Vars.platform = new mindustry.core.Platform() {};
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[CPR] " + text);
    };
    new HeadlessApplication(new Listener(), throwable -> throwable.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[CPR] " + (ok ? "PASS " : "FAIL ") + name);
    if (ok)
      pass++;
    else
      fail++;
  }

  static void run(int frames) {
    for (int i = 0; i < frames; i++) {
      arc.util.Time.delta = 1f;
      Vars.logic.update();
    }
  }

  static Building place(Block block, int x, int y, Team team) {
    int size = Math.max(block.size, 1);
    int ax = x + (size - 1) / 2, ay = y + (size - 1) / 2;
    mindustry.world.Build.beginPlace(null, block, team, ax, ay, 0, null);
    mindustry.world.blocks.ConstructBlock.constructed(Vars.world.tile(ax, ay), block, null,
        (byte) 0, team, null);
    Building build = Vars.world.build(ax, ay);
    if (build != null) {
      try {
        build.updateProximity();
      } catch (Throwable ignored) {
      }
    }
    return build;
  }

  static int itemTotal(Building... builds) {
    arc.struct.ObjectSet<ItemModule> seen = new arc.struct.ObjectSet<>();
    int total = 0;
    for (Building build : builds)
      if (build != null && build.items != null && seen.add(build.items))
        total += build.items.total();
    return total;
  }

  static float liquidTotal(Building... builds) {
    arc.struct.ObjectSet<LiquidModule> seen = new arc.struct.ObjectSet<>();
    float total = 0f;
    for (Building build : builds)
      if (build != null && build.liquids != null && seen.add(build.liquids))
        total += build.liquids.get(Liquids.water) + build.liquids.get(Liquids.cryofluid);
    return total;
  }

  static class Listener implements arc.ApplicationListener {
    @Override
    public void init() {
      try {
        Core.settings.setDataDirectory(Core.files.local(dataDir));
        Vars.loadLocales = false;
        Vars.loadSettings();
        Vars.headless = true;
        Vars.init();
        mindustry.core.UI.loadColors();
        Fonts.loadContentIconsHeadless();
        Vars.content.createBaseContent();
        Vars.mods.loadScripts();
        Vars.content.createModContent();
        Vars.content.init();
        Vars.mods.eachClass(Mod::init);
        if (Vars.logic == null)
          Vars.logic = new Logic();
        if (Vars.netServer == null)
          Vars.netServer = new NetServer();
        if (Vars.netClient == null)
          Vars.netClient = new NetClient();

        Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
        Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
        Vars.state.rules.canGameOver = false;
        Vars.state.rules.waves = false;
        Vars.logic.play();
        run(20);
        for (int y = 35; y < 135; y++)
          for (int x = 20; x < 210; x++) {
            Tile tile = Vars.world.tile(x, y);
            if (tile != null && tile.block() != Blocks.air)
              tile.setBlock(Blocks.air);
          }
        run(5);

        Block mixer = Vars.content.block("cryofluid-mixer");
        if (mixer == null)
          mixer = Vars.content.block("melter");
        if (mixer == null) {
          check("找到组合液体工厂", false);
          System.exit(1);
        }
        int size = Math.max(mixer.size, 1);
        place(Blocks.coreShard, 45, 60, Team.sharded);
        Building a = place(mixer, 60, 60, Team.sharded);
        Building b = place(mixer, 60 + size, 60, Team.sharded);
        run(30);
        if (a == null || b == null || a.items == null || a.liquids == null) {
          check("组合工厂已放下", false);
          System.exit(1);
        }
        a.items.add(Items.copper, 20);
        a.items.add(Items.titanium, 13);
        a.liquids.add(Liquids.water, 10f);
        a.liquids.add(Liquids.cryofluid, 7f);
        run(5);
        int beforeItems = itemTotal(a, b);
        float beforeLiquids = liquidTotal(a, b);

        var file = Core.files.local(dataDir).child("combo-pool-roundtrip.msav");
        SaveIO.save(file);
        run(3);
        SaveIO.load(file);
        Vars.state.set(mindustry.core.GameState.State.playing);
        run(50);

        Building ra = Vars.world.build(60, 60);
        Building rb = Vars.world.build(60 + size, 60);
        int afterItems = itemTotal(ra, rb);
        float afterLiquids = liquidTotal(ra, rb);
        System.out.println("[CPR] 存前 物品=" + beforeItems + " 液体=" + beforeLiquids
            + "；读后 物品=" + afterItems + " 液体=" + afterLiquids);
        check("读档后组合体物品总量不按成员数缩小", afterItems == beforeItems);
        check("读档后组合体液体总量不按成员数缩小", Math.abs(afterLiquids - beforeLiquids) < 0.01f);
        boolean repeatOk = true;
        for (int cycle = 2; cycle <= 4; cycle++) {
          SaveIO.save(file);
          SaveIO.load(file);
          Vars.state.set(mindustry.core.GameState.State.playing);
          run(50);
          Building ca = Vars.world.build(60, 60);
          Building cb = Vars.world.build(60 + size, 60);
          int cycleItems = itemTotal(ca, cb);
          float cycleLiquids = liquidTotal(ca, cb);
          System.out.println("[CPR] 第 " + cycle + " 轮: 物品=" + cycleItems
              + " 液体=" + cycleLiquids);
          repeatOk &= cycleItems == beforeItems && Math.abs(cycleLiquids - beforeLiquids) < 0.01f;
        }
        check("连续多轮存读档库存保持原量", repeatOk);

        // 组合仓库簇：两台各 300，共享池里放 400，存读档后仍应是 400 而不是 400/2。
        Block storage = Vars.content.block("container");
        if (storage == null)
          storage = Vars.content.block("vault");
        if (storage != null) {
          int ssz = Math.max(storage.size, 1);
          Building s1 = place(storage, 80, 60, Team.sharded);
          Building s2 = place(storage, 80 + ssz, 60, Team.sharded);
          run(30);
          s1.items.add(Items.copper, Math.min(400, storage.itemCapacity * 2));
          run(5);
          int storageBefore = itemTotal(s1, s2);
          var storageFile = Core.files.local(dataDir).child("storage-group-roundtrip.msav");
          SaveIO.save(storageFile);
          SaveIO.load(storageFile);
          Vars.state.set(mindustry.core.GameState.State.playing);
          run(50);
          Building rs1 = Vars.world.build(80, 60);
          Building rs2 = Vars.world.build(80 + ssz, 60);
          int storageAfter = itemTotal(rs1, rs2);
          ClassLoader ml = Vars.mods.getMod("combine").main.getClass().getClassLoader();
          Class<?> net = Class.forName("combine.net.ComboNet", true, ml);
          ItemModule panelPool = (ItemModule) net.getMethod("panelItemPool", Building.class)
              .invoke(null, rs1);
          int panelAmount = panelPool == null ? -1 : panelPool.total();
          int panelCap = ((Number) net.getMethod("panelItemCap", Building.class)
              .invoke(null, rs1)).intValue();
          System.out.println("[CPR] 仓库簇存前=" + storageBefore + " 读后=" + storageAfter
              + " 同模块=" + (rs1.items == rs2.items) + " 面板池=" + panelAmount
              + " 面板上限=" + panelCap);
          check("组合仓库簇读档后不按成员数均分库存", storageAfter == storageBefore);
          check("仓库簇读档后面板仍指向整簇共享池",
              rs1.items == rs2.items && panelAmount == storageBefore);
        } else {
          System.out.println("[CPR] SKIP 没有容器方块");
        }

        // 两张本地组合体用连接器接成一张网络：存档里四台成员仍各写一份，读档后必须仍是
        // 一份完整共享池，而不是先按本地组拆成两份。
        Block connector = null;
        for (Block block : Vars.content.blocks())
          if (block.getClass().getName().equals("combine.net.ComboConnector")) {
            connector = block;
            break;
          }
        if (connector != null) {
          int nx = 60, ny = 90;
          Building n1 = place(mixer, nx, ny, Team.sharded);
          Building n2 = place(mixer, nx + size, ny, Team.sharded);
          Building c1 = place(connector, nx + size * 2, ny, Team.sharded);
          Building c2 = place(connector, nx + size * 2 + 1, ny, Team.sharded);
          Building n3 = place(mixer, nx + size * 2 + 2, ny, Team.sharded);
          Building n4 = place(mixer, nx + size * 3 + 2, ny, Team.sharded);
          run(30);
          n1.items.add(Items.copper, 100);
          n1.liquids.add(Liquids.water, 30f);
          run(5);
          int netBefore = itemTotal(n1, n2, n3, n4);
          float netLiquidBefore = liquidTotal(n1, n2, n3, n4);
          var netFile = Core.files.local(dataDir).child("combo-network-roundtrip.msav");
          SaveIO.save(netFile);
          SaveIO.load(netFile);
          Vars.state.set(mindustry.core.GameState.State.playing);
          run(50);
          Building rn1 = Vars.world.build(nx, ny);
          Building rn2 = Vars.world.build(nx + size, ny);
          Building rn3 = Vars.world.build(nx + size * 2 + 2, ny);
          Building rn4 = Vars.world.build(nx + size * 3 + 2, ny);
          int netAfter = itemTotal(rn1, rn2, rn3, rn4);
          float netLiquidAfter = liquidTotal(rn1, rn2, rn3, rn4);
          ClassLoader ml2 = Vars.mods.getMod("combine").main.getClass().getClassLoader();
          Class<?> net = Class.forName("combine.net.ComboNet", true, ml2);
          ItemModule panelPool = (ItemModule) net.getMethod("panelItemPool", Building.class)
              .invoke(null, rn1);
          int panelAmount = panelPool == null ? -1 : panelPool.total();
          int members = ((arc.struct.Seq<?>) net.getMethod("componentMembers", Building.class)
              .invoke(null, rn1)).size;
          System.out.println("[CPR] 连接器网络存前=" + netBefore + "/" + netLiquidBefore
              + " 读后=" + netAfter + "/" + netLiquidAfter + " 成员=" + members
              + " 面板池=" + panelAmount + " 同模块="
              + (rn1.items == rn2.items && rn1.items == rn3.items && rn1.items == rn4.items));
          check("连接器接起的组合体读档后物品总量不变", netAfter == netBefore);
          check("连接器接起的组合体读档后液体总量不变",
              Math.abs(netLiquidAfter - netLiquidBefore) < 0.01f);
          check("连接器网络读档后仍是整张网络共享池",
              members == 4 && panelAmount == netBefore
                  && rn1.items == rn2.items && rn1.items == rn3.items && rn1.items == rn4.items);
        }

        System.out.println("[CPR] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
            + " (pass=" + pass + ")");
        System.exit(fail == 0 ? 0 : 1);
      } catch (Throwable throwable) {
        throwable.printStackTrace();
        System.exit(2);
      }
    }
  }
}
