package combine.dbg;

import arc.Core;
import arc.backend.headless.HeadlessApplication;
import arc.util.Log;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Liquids;
import mindustry.core.Logic;
import mindustry.core.NetClient;
import mindustry.core.NetServer;
import mindustry.game.Gamemode;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Player;
import mindustry.maps.Map;
import mindustry.mod.Mod;
import mindustry.net.Net;
import mindustry.ui.Fonts;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.modules.LiquidModule;

/**
 * 回归：使用液体的组合建筑不能借 {@code block.liquidCapacity=9999} 无限吃液。
 * 同时验证同一共享模块的“源 -> 目标”不会被当成真实搬运而反复成功。
 */
public class LiquidInfiniteAcceptTest {
  static String dataDir = ".";
  static int pass, fail;
  static ClassLoader ml;

  public static void main(String[] args) {
    if (args.length > 0)
      dataDir = args[0];
    Vars.platform = new mindustry.core.Platform() {};
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[LIA] " + text);
    };
    new HeadlessApplication(new Listener(), throwable -> throwable.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[LIA] " + (ok ? "PASS " : "FAIL ") + name);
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

  static float field(Object object, String name) {
    try {
      Class<?> type = object.getClass();
      while (type != null) {
        try {
          var f = type.getDeclaredField(name);
          f.setAccessible(true);
          return f.getFloat(object);
        } catch (NoSuchFieldException ignored) {
          type = type.getSuperclass();
        }
      }
    } catch (Throwable ignored) {
    }
    return -1f;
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
        ml = Vars.mods.getMod("combine").main.getClass().getClassLoader();

        Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
        Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
        Vars.state.rules.canGameOver = false;
        Vars.state.rules.waves = false;
        Vars.logic.play();
        run(20);
        for (int y = 35; y < 135; y++)
          for (int x = 20; x < 220; x++) {
            Tile tile = Vars.world.tile(x, y);
            if (tile != null && tile.block() != Blocks.air)
              tile.setBlock(Blocks.air);
          }
        run(5);

        Block mixer = Vars.content.block("cryofluid-mixer");
        if (mixer == null || !mixer.getClass().getName().contains("CombinedCrafter"))
          mixer = Vars.content.block("melter");
        if (mixer == null) {
          check("找到使用液体的组合建筑", false);
          System.exit(1);
        }
        int size = Math.max(mixer.size, 1);
        Building first = place(mixer, 60, 60, Team.sharded);
        Building second = place(mixer, 60 + size, 60, Team.sharded);
        run(30);
        if (first == null || first.liquids == null) {
          check("组合建筑已放下且有液体模块", false);
          System.exit(1);
        }

        float cap = field(first, "comboTotalLiquidCap");
        if (cap <= 0f)
          cap = Math.max(first.block.liquidCapacity, 1f);

        Building source = Blocks.liquidContainer.newBuilding();
        source.team = Team.sharded;
        source.tile = new Tile(10, 10);
        source.liquids = new LiquidModule();
        source.liquids.add(Liquids.water, cap * 10f + 100f);
        float before = source.liquids.get(Liquids.water);
        boolean accept = first.acceptLiquid(source, Liquids.water);
        first.handleLiquid(source, Liquids.water, before);
        float stored = first.liquids.get(Liquids.water);
        System.out.println("[LIA] " + mixer.name + " cap=" + cap + " 请求=" + before
            + " 接收后池=" + stored + " 假容量=" + first.block.liquidCapacity);
        check("使用液体的组合建筑能接收目标液体", accept);
        check("一次超量灌入后池子不超过真实组合容量", stored <= cap + 0.1f);
        check("同一共享池不会被当成可重复接收的外部源", !first.acceptLiquid(second, Liquids.water));

        System.out.println("[LIA] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
            + " (pass=" + pass + ")");
        System.exit(fail == 0 ? 0 : 1);
      } catch (Throwable throwable) {
        throwable.printStackTrace();
        System.exit(2);
      }
    }
  }
}
