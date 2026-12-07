package combine.dbg;

import arc.backend.headless.HeadlessApplication;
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
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.maps.Map;
import mindustry.mod.Mod;
import mindustry.net.Net;
import mindustry.world.Block;
import mindustry.world.Tile;

/**
 * Regression for "attacking an enemy combination wall makes the game hitch".
 *
 * <p>The old damage path scanned and rewrote every wall in the connected group for every
 * bullet. Destroying the group also copied the entire member list from each member's
 * onRemoved callback, which is quadratic. This test keeps a real player on the enemy team
 * so LinkWall grouping is active, then measures many damage calls and one full-group kill.
 */
public class LinkWallDamagePerfTest implements arc.ApplicationListener {
  static String dataDir = "verify/build/hdt-data";
  static int side = Integer.getInteger("perf.wallSide", 80);
  static int hits = Integer.getInteger("perf.hits", 6000);
  static int pass, fail;

  public static void main(String[] args) {
    if (args.length > 0) dataDir = args[0];
    Vars.platform = new Platform() {};
    Vars.net = new Net(Vars.platform.getNet());
    arc.util.Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.warn.ordinal()) System.out.println("[L] " + text);
    };
    new HeadlessApplication(new LinkWallDamagePerfTest(), t -> t.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[LWDP] " + (ok ? "PASS " : "FAIL ") + name);
    if (ok) pass++;
    else fail++;
  }

  static void run(int frames) {
    for (int i = 0; i < frames; i++) {
      Time.delta = 1f / 60f;
      Vars.logic.update();
    }
  }

  static Building place(Block block, int x, int y, Team team) {
    int size = Math.max(block.size, 1);
    int ax = x + (size - 1) / 2, ay = y + (size - 1) / 2;
    mindustry.world.Build.beginPlace(null, block, team, ax, ay, 0, null);
    mindustry.world.blocks.ConstructBlock.constructed(
        Vars.world.tile(ax, ay), block, null, (byte) 0, team, null);
    Building build = Vars.world.build(ax, ay);
    if (build != null) {
      try { build.created(); } catch (Throwable ignored) {}
      try { build.updateProximity(); } catch (Throwable ignored) {}
    }
    return build;
  }

  static Block find(String name) {
    for (Block block : Vars.content.blocks()) if (block.name.equals(name)) return block;
    return null;
  }

  static int seqSize(Object build) {
    try {
      java.lang.reflect.Field field = build.getClass().getField("seqSize");
      return field.getInt(build);
    } catch (Throwable ignored) {
      return -1;
    }
  }

  static double seconds(long nanos) {
    return nanos / 1_000_000_000.0;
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
      mindustry.ui.Fonts.loadContentIconsHeadless();
      Vars.content.createBaseContent();
      Vars.mods.loadScripts();
      Vars.content.createModContent();
      Vars.content.init();
      Vars.mods.eachClass(Mod::init);
      if (Vars.logic == null) Vars.logic = new Logic();
      if (Vars.netServer == null) Vars.netServer = new NetServer();
      if (Vars.netClient == null) Vars.netClient = new NetClient();

      Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
      Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
      Vars.logic.play();
      run(20);
      for (int y = 20; y < 190; y++) {
        for (int x = 20; x < 250; x++) {
          Tile tile = Vars.world.tile(x, y);
          if (tile != null && tile.block() != Blocks.air) tile.setBlock(Blocks.air);
        }
      }
      run(5);

      Player player = Player.create();
      player.team(Team.crux);
      Groups.player.add(player);

      Block wall = find("copper-wall");
      if (wall == null) {
        System.out.println("[LWDP] missing copper-wall");
        System.exit(3);
      }

      int bx = 40, by = 40, placed = 0;
      Building first = null;
      Building[] members = new Building[side * side];
      for (int y = 0; y < side; y++) {
        for (int x = 0; x < side; x++) {
          Building build = place(wall, bx + x, by + y, Team.crux);
          if (build != null) {
            if (first == null) first = build;
            members[placed++] = build;
          }
        }
      }
      run(3);
      if (first == null) {
        System.out.println("[LWDP] failed to place walls");
        System.exit(3);
      }

      int group = seqSize(first);
      System.out.println("[LWDP] walls=" + placed + " group=" + group + " hits=" + hits);
      check("wall group built", group == placed && placed >= 100);

      double before = totalHealth(members, placed);
      long start = System.nanoTime();
      for (int i = 0; i < hits; i++) members[i % placed].damage(1f);
      double damageSeconds = seconds(System.nanoTime() - start);
      run(1);
      double after = totalHealth(members, placed);

      System.out.println(String.format(java.util.Locale.ROOT,
          "[LWDP] damage %.1fms (%.3fus/hit), health %.1f -> %.1f",
          damageSeconds * 1000.0, damageSeconds * 1_000_000.0 / hits, before, after));
      check("batched hits preserve total damage", before - after > hits * 0.9);
      check("damage path under 400ms for " + hits + " hits", damageSeconds < 0.4);

      start = System.nanoTime();
      first.damage((float) after + 1f);
      double killSeconds = seconds(System.nanoTime() - start);
      int alive = 0;
      for (int i = 0; i < placed; i++) if (members[i] != null && members[i].isValid()) alive++;
      System.out.println(String.format(java.util.Locale.ROOT,
          "[LWDP] full-group kill %.1fms, remaining=%d", killSeconds * 1000.0, alive));
      check("full group is destroyed", alive == 0);
      check("full-group kill under 1000ms", killSeconds < 1.0);

      System.out.println("[LWDP] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
          + " (pass=" + pass + ")");
      System.exit(fail == 0 ? 0 : 1);
    } catch (Throwable t) {
      t.printStackTrace();
      System.exit(2);
    }
  }

  static double totalHealth(Building[] members, int size) {
    double total = 0;
    for (int i = 0; i < size; i++) {
      if (members[i] != null && members[i].isValid()) total += Math.max(0f, members[i].health);
    }
    return total;
  }
}
