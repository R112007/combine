package combine.dbg;

import arc.Core;
import arc.backend.headless.HeadlessApplication;
import arc.util.Log;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Items;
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
import mindustry.world.blocks.payloads.BuildPayload;
import mindustry.world.blocks.payloads.PayloadLoader;
import mindustry.world.modules.ItemModule;

/**
 * 回归：组合仓库被搬成建筑载荷后，不能继续引用原来仓库组的共享模块。
 *
 * <p>用户场景：仓库放到 PayloadLoader 上以后，和旁边仓库的连接/容量状态不刷新。
 * 根因是离场仓库只从登记表删除，没有先切断 {@code items} 引用；PayloadLoader 继续
 * 往载荷装货时会写进旧组，卸载后也带着旧模块回来。
 */
public class PayloadStorageRefreshTest {
  static String dataDir = ".";
  static int pass, fail;
  static ClassLoader combineLoader;

  public static void main(String[] args) {
    if (args.length > 0)
      dataDir = args[0];
    Vars.platform = new mindustry.core.Platform() {};
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (level, text) -> {
      if (level.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[PSR] " + text);
    };
    new HeadlessApplication(new Listener(), throwable -> throwable.printStackTrace());
  }

  static void check(String name, boolean ok) {
    System.out.println("[PSR] " + (ok ? "PASS " : "FAIL ") + name);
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

  static long distinctCopper(Building... builds) {
    arc.struct.ObjectSet<ItemModule> seen = new arc.struct.ObjectSet<>();
    long total = 0L;
    for (Building build : builds) {
      if (build != null && build.items != null && seen.add(build.items))
        total += build.items.get(Items.copper);
    }
    return total;
  }

  static Object field(Object object, String name) {
    try {
      Class<?> type = object.getClass();
      while (type != null) {
        try {
          var field = type.getDeclaredField(name);
          field.setAccessible(true);
          return field.get(object);
        } catch (NoSuchFieldException ignored) {
          type = type.getSuperclass();
        }
      }
    } catch (Throwable ignored) {
    }
    return null;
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

        combineLoader = Vars.mods.getMod("combine").main.getClass().getClassLoader();
        Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
        Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
        Vars.state.rules.canGameOver = false;
        Vars.state.rules.waves = false;
        Vars.logic.play();
        run(20);
        for (int y = 35; y < 140; y++)
          for (int x = 20; x < 220; x++) {
            Tile tile = Vars.world.tile(x, y);
            if (tile != null && tile.block() != Blocks.air)
              tile.setBlock(Blocks.air);
          }
        run(5);

        Block storage = null;
        for (Block block : Vars.content.blocks())
          if (block.getClass().getName().equals("combine.storage.CombinedStorageBlock")) {
            storage = block;
            break;
          }
        if (storage == null) {
          check("找到组合仓库方块", false);
          System.exit(1);
        }
        int size = Math.max(storage.size, 1);
        Building first = place(storage, 60, 60, Team.sharded);
        Building second = place(storage, 60 + size, 60, Team.sharded);
        Block nodeBlock = null;
        for (Block block : Vars.content.blocks())
          if (block.getClass().getName().equals("combine.net.ComboNode")) {
            nodeBlock = block;
            break;
          }
        Building node = nodeBlock == null ? null : place(nodeBlock, 60, 62, Team.sharded);
        run(30);
        check("相邻仓库默认共用一份物品模块", first != null && second != null && first.items == second.items);
        Class<?> comboNet = Class.forName("combine.net.ComboNet", true, combineLoader);
        int panelCap = ((Number) comboNet.getMethod("panelItemCap", Building.class)
            .invoke(null, second)).intValue();
        int expectedCap = storage.itemCapacity * 2;
        System.out.println("[PSR] 仓库悬浮面板上限=" + panelCap + " 两台基础和=" + expectedCap);
        check("仓库悬浮面板上限按整簇相加", panelCap == expectedCap);
        if (node != null) {
          node.getClass().getMethod("addLink", Building.class).invoke(node, first);
          run(10);
          check("节点已显式链接仓库",
              ((arc.struct.IntSeq) field(node, "links")).contains(first.pos()));
        }
        first.items.add(Items.copper, 60);
        run(10);

        BuildPayload payload = new BuildPayload(first);
        Vars.world.tile(first.tileX(), first.tileY()).setBlock(Blocks.air);
        run(20);

        Building remaining = Vars.world.build(second.tileX(), second.tileY());
        long detachedCopper = payload.build.items == null ? -1 : payload.build.items.get(Items.copper);
        long remainingCopper = remaining == null || remaining.items == null ? -1
            : remaining.items.get(Items.copper);
        System.out.println("[PSR] 搬成载荷: 载荷铜=" + detachedCopper + " 世界剩余铜=" + remainingCopper
            + " 同模块=" + (payload.build.items == remaining.items));
        check("载荷立即脱离旧仓库模块", payload.build.items != remaining.items);
        check("拆分后铜总量守恒(60)", distinctCopper(payload.build, remaining) == 60);
        if (node != null)
          check("仓库搬走后节点里的旧链接坐标被清掉",
              !((arc.struct.IntSeq) field(node, "links")).contains(first.pos()));

        Block loaderBlock = Vars.content.block("payload-loader");
        Building loader = loaderBlock == null ? null : place(loaderBlock, 50, 60, Team.sharded);
        if (loader instanceof PayloadLoader.PayloadLoaderBuild pb) {
          pb.payload = payload;
          run(10);
          boolean payloadAccepts = payload.build.acceptItem(payload.build, Items.copper);
          int beforeLoad = payload.build.items.get(Items.copper);
          payload.build.handleItem(payload.build, Items.copper);
          int afterLoad = payload.build.items.get(Items.copper);
          System.out.println("[PSR] PayloadLoader 内: 载荷铜=" + payload.build.items.get(Items.copper)
              + " 世界剩余铜=" + remaining.items.get(Items.copper)
              + " 同模块=" + (payload.build.items == remaining.items));
          check("PayloadLoader 可以从载荷自身往仓库装物品",
              payloadAccepts && afterLoad == beforeLoad + 1);
          // 这条检查只是证明入口允许“自装”，把测试注入的 1 个铜收回，保持后续守恒断言。
          payload.build.items.remove(Items.copper, 1);
          check("PayloadLoader 装货期间仍与旧组分离", payload.build.items != remaining.items);
          pb.payload = null;
        }

        Building third = place(storage, 60 + size * 2, 60, Team.sharded);
        run(30);
        check("新仓库与相邻旧仓库重新成组", third != null && remaining.items == third.items);
        check("再次并组后世界库存没把载荷那份算进去",
            remaining.items.get(Items.copper) + payload.build.items.get(Items.copper) == 60);

        payload.place(Vars.world.tile(60, 60));
        run(30);
        Building restored = Vars.world.build(60, 60);
        System.out.println("[PSR] 载荷卸回: restored=" + (restored != null)
            + " 同模块=" + (restored != null && restored.items == remaining.items)
            + " 总铜=" + distinctCopper(restored, remaining, third));
        check("卸回后重新相邻并组", restored != null && restored.items == remaining.items);
        check("卸回后铜总量仍为 60", distinctCopper(restored, remaining, third) == 60);

        // merge 同时加载时：合体炮台也必须有 combine 的详情/共享悬浮面板入口。
        if (Vars.mods.getMod("merge") != null) {
          Block superTurret = Vars.content.block("super-turret-2");
          Building turret = superTurret == null ? null : place(superTurret, 90, 60, Team.sharded);
          Player player = Player.create();
          player.id(0);
          player.name = "tester";
          player.locale = "en";
          player.team(Team.sharded);
          Vars.player = player;
          Class<?> detail = Class.forName("combine.coop.CoopPanel", true, combineLoader);
          Class<?> share = Class.forName("combine.net.ComboSharePanel", true, combineLoader);
          boolean detailOk = turret != null
              && (Boolean) detail.getMethod("showable", Building.class).invoke(null, turret);
          boolean shareOk = turret != null
              && (Boolean) share.getMethod("showable", Building.class).invoke(null, turret);
          System.out.println("[PSR] 跨模组合体炮台: " + (turret == null ? "没摆出" : turret.block.name)
              + " 详情面板=" + detailOk + " 共享面板=" + shareOk);
          check("merge 合体炮台能打开详情悬浮面板", detailOk);
          check("merge 合体炮台能打开共享配置悬浮面板", shareOk);
        } else {
          System.out.println("[PSR] SKIP 没有 merge，跨模组面板入口未验");
        }

        System.out.println("[PSR] RESULT " + (fail == 0 ? "ALL PASS" : fail + " FAILED")
            + " (pass=" + pass + ")");
        System.exit(fail == 0 ? 0 : 1);
      } catch (Throwable throwable) {
        throwable.printStackTrace();
        System.exit(2);
      }
    }
  }
}
