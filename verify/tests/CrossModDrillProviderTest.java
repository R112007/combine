package combine.dbg;

import arc.backend.headless.HeadlessApplication;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.core.Logic;
import mindustry.core.NetClient;
import mindustry.core.NetServer;
import mindustry.core.Platform;
import mindustry.core.UI;
import mindustry.game.Gamemode;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.maps.Map;
import mindustry.mod.Mod;
import mindustry.net.Net;
import mindustry.ui.Fonts;
import mindustry.world.Block;
import mindustry.world.Tile;

/**
 * combine 与 merge 同时启用时，只允许 merge 接管原版钻头。
 *
 * <p>combine 仍保留自己的钻头实现供单独加载时使用，但不能在双模组环境里再次替换
 * merge 已经接管的内容表，否则两套 OreShadow/CombinedDrill 会争抢 id 和存档状态。
 */
public class CrossModDrillProviderTest implements arc.ApplicationListener {
  static String dataDir = "";
  static int pass, fail;

  public static void main(String[] args) {
    if (args.length > 0)
      dataDir = args[0];
    Vars.platform = new Platform() {
    };
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[XDP] " + text);
    };
    new HeadlessApplication(new CrossModDrillProviderTest(), t -> t.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[XDP] " + (ok ? "PASS " : "FAIL ") + name);
    if (ok)
      pass++;
    else
      fail++;
  }

  static void run(int frames) {
    for (int i = 0; i < frames; i++) {
      Time.delta = 1f;
      Vars.logic.update();
    }
  }

  static Building place(Block block, int x, int y) {
    int ax = x + (Math.max(block.size, 1) - 1) / 2;
    int ay = y + (Math.max(block.size, 1) - 1) / 2;
    mindustry.world.Build.beginPlace(null, block, Team.sharded, ax, ay, 0, null);
    mindustry.world.blocks.ConstructBlock.constructed(
        Vars.world.tile(ax, ay), block, null, (byte) 0, Team.sharded, null);
    Building build = Vars.world.build(ax, ay);
    if (build != null) {
      try {
        build.updateProximity();
      } catch (Throwable ignored) {
      }
      try {
        build.onProximityUpdate();
      } catch (Throwable ignored) {
      }
    }
    return build;
  }

  @Override
  public void init() {
    try {
      arc.Core.settings.setDataDirectory(arc.Core.files.local(dataDir));
      Vars.loadLocales = false;
      Vars.loadSettings();
      Vars.headless = true;
      Vars.init();
      UI.loadColors();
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

      check("combine 已加载",
          Vars.mods.getMod("combine") != null && Vars.mods.getMod("combine").enabled());
      check("merge 已加载",
          Vars.mods.getMod("merge") != null && Vars.mods.getMod("merge").enabled());

      Block drill = Vars.content.block("mechanical-drill");
      Block shadow = Vars.content.block("shadow-mechanical-drill");
      String drillClass = drill == null ? "null" : drill.getClass().getName();
      String shadowClass = shadow == null ? "null" : shadow.getClass().getName();
      System.out.println("[XDP] drill=" + drillClass + " shadow=" + shadowClass);
      check("双模组环境由 merge 接管原版钻头",
          drill != null && drillClass.equals("merge.production.CombinedDrill"));
      check("只生成 merge 的 1x1 阴影钻头",
          shadow != null && shadowClass.equals("merge.production.CombinedDrill") && shadow.size == 1);

      Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
      Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
      Vars.state.rules.canGameOver = false;
      Vars.state.rules.waves = false;
      Vars.logic.play();
      run(20);
      for (int y = 40; y < 90; y++)
        for (int x = 40; x < 110; x++) {
          Tile tile = Vars.world.tile(x, y);
          if (tile != null && tile.block() != Blocks.air)
            tile.setBlock(Blocks.air);
        }
      run(5);

      Building first = place(drill, 60, 60);
      Building second = place(drill, 60 + drill.size, 60);
      run(30);
      check("merge 的两台相邻钻头仍共享物品池",
          first != null && second != null && first.items == second.items);
      check("merge 的两台相邻钻头仍共享液体池",
          first != null && second != null && first.liquids == second.liquids);

      System.out.println("[XDP] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
          + " (pass=" + pass + ")");
      System.exit(fail == 0 ? 0 : 1);
    } catch (Throwable t) {
      t.printStackTrace();
      System.exit(2);
    }
  }
}
