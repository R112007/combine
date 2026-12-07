package combine.dbg;

import arc.Core;
import arc.backend.headless.HeadlessApplication;
import arc.struct.Seq;
import arc.util.Log;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.core.Logic;
import mindustry.core.NetClient;
import mindustry.core.NetServer;
import mindustry.game.Gamemode;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.maps.Map;
import mindustry.mod.Mod;
import mindustry.net.Net;
import mindustry.type.Item;
import mindustry.ui.Fonts;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.ItemTurret;

/**
 * 不同弹药炮塔互相贴着时的更新耗时。
 *
 * <p>旧实现每台成员每 tick 都从共享池抽一次，而且每抽一发都重新归一化整组弹仓、
 * 再遍历整组找弹药归属；N 台不同弹药会形成 N×弹药种类×N 的重复工作。
 */
public class TurretMixedAmmoPerfTest {
  static String dataDir = ".";
  static int pass, fail;

  public static void main(String[] args) {
    if (args.length > 0)
      dataDir = args[0];
    Vars.platform = new mindustry.core.Platform() {};
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[TMP] " + text);
    };
    new HeadlessApplication(new Listener(), throwable -> throwable.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[TMP] " + (ok ? "PASS " : "FAIL ") + name);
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
        for (int y = 30; y < 150; y++)
          for (int x = 15; x < 230; x++) {
            Tile tile = Vars.world.tile(x, y);
            if (tile != null && tile.block() != Blocks.air)
              tile.setBlock(Blocks.air);
          }
        run(5);

        Block turret = Vars.content.block("cyclone");
        ItemTurret itemTurret = turret instanceof ItemTurret it0 ? it0 : null;
        if (itemTurret == null || itemTurret.ammoTypes == null || itemTurret.ammoTypes.size < 2) {
          for (Block block : Vars.content.blocks())
            if (block instanceof ItemTurret it && it.ammoTypes != null && it.ammoTypes.size >= 2) {
              turret = block;
              itemTurret = it;
              break;
            }
        }
        if (!(turret instanceof ItemTurret) || itemTurret.ammoTypes == null
            || itemTurret.ammoTypes.size < 2) {
          check("找到至少两种弹药的组合炮塔", false);
          System.exit(1);
        }

        Seq<Item> ammo = new Seq<>();
        ammo.addAll(itemTurret.ammoTypes.keys());
        int size = Math.max(turret.size, 1);
        int side = 6;
        Building lead = null;
        for (int gy = 0; gy < side; gy++)
          for (int gx = 0; gx < side; gx++) {
            Building build = place(turret, 60 + gx * size, 60 + gy * size, Team.sharded);
            if (build != null) {
              build.configured(null, ammo.get((gx + gy) % ammo.size));
              if (lead == null)
                lead = build;
            }
          }
        run(40);
        if (lead == null || lead.items == null) {
          check("炮塔组已放下", false);
          System.exit(1);
        }
        for (Item item : ammo)
          lead.items.add(item, 200);
        run(30);

        @SuppressWarnings("unchecked")
        Seq<Building> groupBuilds = new Seq<>();
        groupBuilds.addAll((Seq<Building>) lead.getClass().getMethod("group").invoke(lead));
        long start = System.nanoTime();
        for (int tick = 0; tick < 300; tick++) {
          // 模拟持续消耗：每 tick 清空弹仓并补货，强制每次 updateTile 都走供弹热路径。
          for (Building member : groupBuilds) {
            if (member instanceof mindustry.world.blocks.defense.turrets.Turret.TurretBuild tb) {
              tb.ammo.clear();
              tb.totalAmmo = 0;
            }
          }
          for (Item item : ammo)
            lead.items.add(item, 4);
          arc.util.Time.delta = 1f;
          Vars.logic.update();
        }
        double ms = (System.nanoTime() - start) / 1_000_000d;
        int group = groupBuilds.size;
        System.out.println("[TMP] " + turret.name + " x" + group + " 弹药种类=" + ammo.size
            + " 300 tick=" + String.format("%.1f", ms) + "ms 平均="
            + String.format("%.3f", ms / 300d) + "ms/tick");
        check("不同弹药炮塔贴放后无明显数量级退化", ms < 2500d);

        System.out.println("[TMP] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
            + " (pass=" + pass + ")");
        System.exit(fail == 0 ? 0 : 1);
      } catch (Throwable throwable) {
        throwable.printStackTrace();
        System.exit(2);
      }
    }
  }
}
