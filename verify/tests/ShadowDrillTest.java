package combine.dbg;

import arc.*;
import arc.backend.headless.HeadlessApplication;
import arc.files.Fi;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.io.SaveFileReader;
import mindustry.io.SaveIO;
import mindustry.maps.Map;
import mindustry.mod.*;
import mindustry.net.Net;
import mindustry.net.NetworkIO;
import mindustry.ui.Fonts;
import mindustry.world.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;

/**
 * 用户 2026-10-08（第三版）：阴影上的钻头**实际占地也压成 1x1**，一片阴影 = 一个"资源输出站"，
 * 里面的钻头越多产量越大，可以通水加速 —— 本质和合体工厂 / 合体炮台同一套。
 *
 * <p>（模组类不在 javac 的 classpath 上，全部走反射 —— 和别的回归测试同口径。）
 */
public class ShadowDrillTest implements ApplicationListener {
  static String dataDir = "/tmp/mp_coop/data";
  static int pass = 0, fail = 0;
  static ClassLoader ml;
  static Class<?> clsShadow; // combine.production.OreShadow
  static Class<?> clsDrill;  // combine.production.CombinedDrill

  public static void main(String[] a) {
    if (a.length > 0)
      dataDir = a[0];
    Vars.platform = new Platform() {
    };
    Vars.net = new Net(Vars.platform.getNet());
    Log.logger = (l, t) -> {
      if (l.ordinal() >= arc.util.Log.LogLevel.err.ordinal())
        System.out.println("[SD] " + t);
    };
    new HeadlessApplication(new ShadowDrillTest(), t -> t.printStackTrace());
  }

  static void check(String n, boolean ok) {
    System.out.println("[SD] " + (ok ? "PASS " : "FAIL ") + n);
    if (ok)
      pass++;
    else
      fail++;
  }

  /** 调实例方法（签名不含自己）。 */
  static Object call(Class<?> c, String name, Class<?>[] sig, Object target) {
    try {
      var m = sig == null ? c.getMethod(name) : c.getMethod(name, sig);
      m.setAccessible(true);
      return m.invoke(target);
    } catch (Throwable t) {
      System.out.println("[SD] 调实例 " + c.getSimpleName() + "." + name + " 失败: " + t);
      return null;
    }
  }

  static Object callStatic(Class<?> c, String name, Class<?>[] sig, Object... args) {
    try {
      var m = sig == null ? c.getMethod(name) : c.getMethod(name, sig);
      m.setAccessible(true);
      return m.invoke(null, args);
    } catch (Throwable t) {
      System.out.println("[SD] 调 " + c.getSimpleName() + "." + name + " 失败: " + t);
      return null;
    }
  }

  static int size() {
    return ((Number) callStatic(clsShadow, "size", null)).intValue();
  }

  /** 框一片矿物地板（只认有矿的格子）。 */
  static int mark(int x1, int y1, int x2, int y2) {
    int[] r = (int[]) callStatic(clsShadow, "toggle",
        new Class<?>[] { int.class, int.class, int.class, int.class }, x1, y1, x2, y2);
    return r == null ? -1 : r[0];
  }

  /** 一个建筑在地图区里写出去的字节数（原版 writeMap 就是 1 字节 version + writeAll）。 */
  static int mapBytes(Building build) {
    try {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      DataOutputStream dos = new DataOutputStream(bos);
      Writes w = new Writes(dos);
      w.b(build.version());
      build.writeAll(w);
      dos.flush();
      return bos.toByteArray().length;
    } catch (Throwable t) {
      System.out.println("[SD] mapBytes 失败: " + t);
      return -1;
    }
  }

  /**
   * 按原版读档那一套读回来（1 字节 version → readAll(version)），返回"一共读掉多少字节"。
   * 写出去多少就读回来多少才算对称 —— 少读/多读都会让整片地图区错位。
   */
  static int readBackConsumed(Building build) {
    try {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      DataOutputStream dos = new DataOutputStream(bos);
      Writes w = new Writes(dos);
      w.b(build.version());
      build.writeAll(w);
      dos.flush();
      byte[] data = bos.toByteArray();
      ByteArrayInputStream bis = new ByteArrayInputStream(data);
      Reads r = new Reads(new DataInputStream(bis));
      byte rev = r.b();
      build.readAll(r, rev);
      return data.length - bis.available();
    } catch (Throwable t) {
      System.out.println("[SD] readBack 失败: " + t);
      return -2;
    }
  }

  /** 世界里这种方块还有几台。 */
  static int countBlocks(Block b) {
    int n = 0;
    for (int i = 0; i < Vars.world.width() * Vars.world.height(); i++) {
      Tile t = Vars.world.tiles.geti(i);
      if (t != null && t.build != null && t.build.block == b)
        n++;
    }
    return n;
  }

  static void run(int f) {
    for (int i = 0; i < f; i++) {
      arc.util.Time.delta = 1f;
      Vars.logic.update();
    }
  }

  static Building place(Block b, int x, int y) {
    int size = Math.max(b.size, 1);
    int ax = x + (size - 1) / 2, ay = y + (size - 1) / 2;
    mindustry.world.Build.beginPlace(null, b, Team.sharded, ax, ay, 0, null);
    mindustry.world.blocks.ConstructBlock.constructed(Vars.world.tile(ax, ay), b, null, (byte) 0, Team.sharded,
        null);
    Building bu = Vars.world.build(ax, ay);
    if (bu != null) {
      try {
        bu.updateProximity();
      } catch (Throwable ignored) {
      }
      try {
        bu.onProximityUpdate();
      } catch (Throwable ignored) {
      }
    }
    return bu;
  }

  static void clearArea() {
    for (int y = 25; y < 175; y++)
      for (int x = 10; x < 250; x++) {
        Tile t = Vars.world.tile(x, y);
        if (t != null && t.block() != Blocks.air)
          t.setBlock(Blocks.air);
      }
    run(5);
  }

  static void floor(int x0, int y0, int x1, int y1, Block f) {
    for (int y = y0; y <= y1; y++)
      for (int x = x0; x <= x1; x++) {
        Tile t = Vars.world.tile(x, y);
        if (t != null)
          t.setFloor((mindustry.world.blocks.environment.Floor) f);
      }
  }

  static int fieldInt(Object o, String name) {
    try {
      for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass())
        try {
          var f = c.getDeclaredField(name);
          f.setAccessible(true);
          return f.getInt(o);
        } catch (NoSuchFieldException ignored) {
        }
    } catch (Throwable ignored) {
    }
    return Integer.MIN_VALUE;
  }

  static Object fieldObj(Object o, String name) {
    try {
      for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass())
        try {
          var f = c.getDeclaredField(name);
          f.setAccessible(true);
          return f.get(o);
        } catch (NoSuchFieldException ignored) {
        }
    } catch (Throwable ignored) {
    }
    return null;
  }

  /** 这台建筑所在组合体的大小（整组共用同一个 {@code comboGroup}）。 */
  static int groupSize(Object build) {
    Object grp = fieldObj(build, "comboGroup");
    return grp instanceof Seq<?> s ? s.size : -1;
  }

  /** 计划列表摘要（1x1 压格版本显示成 1x1）。 */
  static String describe(Seq<mindustry.entities.units.BuildPlan> plans, Block small) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < plans.size; i++) {
      var p = plans.get(i);
      if (p == null)
        continue;
      sb.append(p.x).append(',').append(p.y).append('(')
          .append(p.block == null ? "null" : (p.block == small ? "1x1" : p.block.name)).append(") ");
    }
    return sb.length() == 0 ? "-" : sb.toString().trim();
  }

  /** 列表里有没有落在这一格的计划。 */
  static boolean hasAt(Seq<mindustry.entities.units.BuildPlan> plans, int x, int y) {
    for (int i = 0; i < plans.size; i++) {
      var p = plans.get(i);
      if (p != null && p.x == x && p.y == y)
        return true;
    }
    return false;
  }

  static void setField(Object o, String name, Object v) {
    try {
      for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass())
        try {
          var f = c.getDeclaredField(name);
          f.setAccessible(true);
          f.set(o, v);
          return;
        } catch (NoSuchFieldException ignored) {
        }
    } catch (Throwable ignored) {
    }
  }

  @Override
  public void init() {
    try {
      Core.settings.setDataDirectory(Core.files.local(dataDir));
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
      Map map = Vars.maps.all().find(m -> m.name().contains("Archipelago"));
      Vars.world.loadMap(map, map.applyRules(Gamemode.survival));
      Vars.logic.play();
      run(20);
      clearArea();

      Mods.LoadedMod mod = Vars.mods.getMod("combine");
      check("combine 模组已加载", mod != null);
      if (mod == null) {
        System.exit(2);
        return;
      }
      ml = mod.main.getClass().getClassLoader();
      clsShadow = Class.forName("combine.production.OreShadow", true, ml);
      clsDrill = Class.forName("combine.production.CombinedDrill", true, ml);

      // ---------- A：每种钻头有一个"压成 1x1"的隐藏版本（玩家看不到新建筑） ----------
      Block drill = Vars.content.block("mechanical-drill");
      Block small = Vars.content.block("shadow-mechanical-drill");
      check("机械钻头 = " + (drill == null ? "null" : drill.getClass().getSimpleName())
          + "，压格版本 = " + (small == null ? "null" : small.getClass().getSimpleName()),
          drill != null && small != null
              && small.getClass().getName().equals("combine.production.CombinedDrill"));
      if (drill == null || small == null) {
        System.out.println("[SD] RESULT 装配缺失，后面没法测");
        System.exit(2);
        return;
      }
      check("压格版本只占 1 格（size=" + small.size + "）", small.size == 1);
      Number mine = (Number) call(clsDrill, "mineSize", null, small);
      check("压格版本按原来的 2x2 算矿（mineSize=" + mine + "）", mine != null && mine.intValue() == 2);
      check("压格版本不进建造菜单（visibility=" + small.buildVisibility + "）",
          small.buildVisibility == mindustry.world.meta.BuildVisibility.hidden);
      check("压格版本有名字（" + small.localizedName + "）", small.localizedName != null);
      // 【用户 2026-10-10 报"放置合体钻头还不消耗材料"】压格版本必须保留原钻头的造价。
      // 这份 requirements 是两处的唯一口径：客户端 BuilderComp 的"核心有没有料"那一关（缺料就不施工），
      // 以及原版拆除时 ConstructBuild 按 requirements 退料（下面 B2 段锁的就是这一条）。
      {
        mindustry.type.ItemStack[] req = small.requirements;
        StringBuilder sb = new StringBuilder();
        int sum = 0;
        if (req != null)
          for (mindustry.type.ItemStack st : req) {
            sb.append(st.item.name).append('=').append(st.amount).append(' ');
            sum += st.amount;
          }
        System.out.println("[SD] 压格版本造价: [" + sb.toString().trim() + "]");
        check("压格版本保留原钻头造价（放合体钻头要花材料，共 " + sum + "）",
            req != null && req.length > 0 && sum > 0 && drill.requirements != null
                && req.length == drill.requirements.length);
      }
      check("压格版本给了解锁兜底（alwaysUnlocked，战役/联机不会被当成没解锁）", small.alwaysUnlocked);

      Block core = Vars.content.block("core-shard");
      place(core, 30, 150);
      run(10);
      floor(40, 40, 110, 90, Blocks.oreCopper);

      // ---------- B：落地时自动压成 1x1（物理占地，不是只画小） ----------
      mark(60, 70, 66, 74);
      int zone = size();
      System.out.println("[SD] 阴影标记 " + zone + " 格");
      check("阴影记下的格子数 35（" + zone + "）", zone == 35);
      var onNewPlan = clsDrill.getMethod("onNewPlan", mindustry.entities.units.BuildPlan.class);
      onNewPlan.setAccessible(true);
      mindustry.entities.units.BuildPlan plan = new mindustry.entities.units.BuildPlan(60, 70, 0, drill);
      onNewPlan.invoke(drill, plan);
      check("阴影上摆钻头：plan 被换成压格版本（" + (plan.block == null ? "null" : plan.block.name) + "）",
          plan.block == small);
      Building a = place(plan.block, plan.x, plan.y);
      run(5);
      System.out.println("[SD] 压格钻头落在 " + (a == null ? "null" : a.tileX() + "," + a.tileY())
          + "，方块 size=" + (a == null ? -1 : a.block.size)
          + "，右边那格 = " + (a == null ? "?" : String.valueOf(Vars.world.tile(a.tileX() + 1, a.tileY()).block().name)));
      check("它真的只占 1 格（右边那格是空的）",
          a != null && a.block.size == 1 && Vars.world.tile(a.tileX() + 1, a.tileY()).block() == Blocks.air);
      int aDom = fieldInt(a, "dominantItems");
      check("还是按原来 2x2 那 4 格矿算（" + aDom + "）", aDom == 4);

      // 【用户报的"阴影上摆钻头、点建造后钻头直接消失"】落地换的是 hidden 方块，
      // 原版 validPlace 读 isPlaceable()（默认含 isVisible()）→ hidden 一律非法、plan 被丢掉。
      // 这里把"原始放置判据"也锁进回归。
      boolean vpSmall = mindustry.world.Build.validPlace(small, Team.sharded, 62, 72, 0, true, false);
      boolean vpBig = mindustry.world.Build.validPlace(drill, Team.sharded, 74, 60, 0, true, false);
      System.out.println("[SD] 原版放置判据：压格版本=" + vpSmall + "（对照 普通版=" + vpBig + "）");
      check("压格版本在矿上能通过原版放置判据（validPlace=" + vpSmall + "）", vpSmall);
      check("普通版对照同样是 true", vpBig);

      // ---------- C：同一片阴影 = 一个资源输出站（共池、共液） ----------
      Building b1 = place(small, 64, 72);
      run(30);
      check("同区域两台压格钻头共用物品池", a.items == b1.items);
      check("同区域两台压格钻头共用液体池", a.liquids == b1.liquids);
      Object grp = fieldObj(a, "comboGroup");
      int gsize = grp instanceof Seq<?> s2 ? s2.size : -1;
      System.out.println("[SD] 同区域两台压格钻头 comboGroup.size=" + gsize);
      check("同区域的压格钻头并成一组（group=" + gsize + "）", gsize == 2);
      // 通水：随便往一台里灌水，两台都该看到（= 通水给任意一台就能加速整站）
      a.liquids.add(Liquids.water, 8f);
      run(2);
      System.out.println("[SD] 往一台灌水 8：a=" + a.liquids.get(Liquids.water) + " b=" + b1.liquids.get(Liquids.water)
          + " 效率a=" + a.efficiency + " 效率b=" + b1.efficiency);
      check("水是整站共享的（两台都读到）",
          a.liquids.get(Liquids.water) > 0.01f && b1.liquids.get(Liquids.water) > 0.01f);

      // ---------- D：输出站任意一边都能出物品 ----------
      Building out = place(Vars.content.block("container"), 67, 70); // 占 67..68，只挨着区域最后一列 (66,*)
      boolean nearDrill = out != null && a != null
          && Math.abs(out.tileX() - a.tileX()) <= 2 && Math.abs(out.tileY() - a.tileY()) <= 2;
      int before = out == null || out.items == null ? -1 : out.items.total();
      run(900);
      int after = out == null || out.items == null ? -1 : out.items.total();
      System.out.println("[SD] 区域另一边（" + (out == null ? "null" : out.tileX() + "," + out.tileY())
          + "，离钻头 " + (a == null ? "?" : a.tileX() + "," + a.tileY()) + "）的容器：" + before + " → " + after);
      check("物品从输出站任意一边送了出去（收到 " + after + "）", after > 0);
      check("这个出口不在钻头旁边（" + nearDrill + "）", !nearDrill);

      // ---------- D2：每台给整站加「原来那 size×size 铺满矿物」的效率（不看脚下实际几格矿） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.stone);
      floor(60, 70, 60, 70, Blocks.oreCopper);
      floor(64, 70, 65, 70, Blocks.oreCopper);   // 同一片区域里另外几格矿
      mark(60, 69, 65, 71);                       // 只记下"有矿的格子"→ 3 格
      Building sparse = place(small, 60, 70);     // 它自己 2x2 里只有 (60,70) 一格有矿
      run(30);
      int sparseDom = fieldInt(sparse, "dominantItems");
      System.out.println("[SD] 脚下只有 1 格矿时 dominantItems=" + sparseDom
          + "（铺满口径应为 4，按实际矿位只有 1）");
      check("每个钻头按「原来大小铺满矿物」给整站（" + sparseDom + " == 4）", sparseDom == 4);
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      run(5);

      // ---------- E：不在阴影上的钻头照原版（自己 2x2 那 4 格） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      run(5);
      Building plain = place(drill, 80, 60);
      run(5);
      int pDom = fieldInt(plain, "dominantItems");
      System.out.println("[SD] 不在阴影上的钻头 dominantItems=" + pDom + "，size=" + plain.block.size);
      check("不在阴影上就照原版（size=2、4 格矿）", pDom == 4 && plain.block.size == 2);
      check("清掉阴影后区域为空（" + size() + "）", size() == 0);

      // ---------- E2：一个框里有多矿时，面板数据 + 单矿切换 ----------
      // 客户端会给多种矿弹选择面板；无头这里锁住面板背后的数据口径：
      // 框里能识别 2 种矿，选择铜时只切换铜格，不能顺手把铅也加进阴影。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.stone);
      floor(60, 70, 62, 72, Blocks.oreCopper);
      floor(63, 70, 65, 72, Blocks.oreLead);
      Object countsObj = callStatic(clsShadow, "oresInArea",
          new Class<?>[] { int.class, int.class, int.class, int.class }, 60, 70, 65, 72);
      @SuppressWarnings("unchecked")
      arc.struct.ObjectIntMap<mindustry.type.Item> counts =
          (arc.struct.ObjectIntMap<mindustry.type.Item>) countsObj;
      int copperCount = counts == null ? -1 : counts.get(Items.copper, 0);
      int leadCount = counts == null ? -1 : counts.get(Items.lead, 0);
      System.out.println("[SD] 混合矿框选: " + (counts == null ? "null" : counts.size)
          + " 种（铜 " + copperCount + " 格 / 铅 " + leadCount + " 格）");
      check("混合矿框选能列出 2 种矿物", counts != null && counts.size == 2
          && copperCount == 9 && leadCount == 9);
      try {
        var toggleOre = clsShadow.getMethod("toggle",
            int.class, int.class, int.class, int.class, mindustry.type.Item.class);
        int[] picked = (int[]) toggleOre.invoke(null, 60, 70, 65, 72, Items.copper);
        System.out.println("[SD] 选择铜后: +" + picked[0] + " / -" + picked[1]
            + "，阴影总数 " + size());
        check("选择一种矿只加入该矿的 9 格", picked[0] == 9 && picked[1] == 0 && size() == 9);
        int[] pickedLead = (int[]) toggleOre.invoke(null, 60, 70, 65, 72, Items.lead);
        check("再选另一种矿只切换另一种的 9 格",
            pickedLead[0] == 9 && pickedLead[1] == 0 && size() == 18);
        int[] removeCopper = (int[]) toggleOre.invoke(null, 60, 70, 65, 72, Items.copper);
        check("同一种矿再框一次只移除该矿",
            removeCopper[0] == 0 && removeCopper[1] == 9 && size() == 9);
      } catch (Throwable t) {
        System.out.println("[SD] 单矿切换调用失败: " + t);
        check("按矿物选择切换阴影", false);
      }
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      run(5);

      // ---------- F：阴影存档块能写能读 ----------
      mark(60, 70, 62, 74);
      int marked = size();
      Class<?> clsChunk = Class.forName("combine.production.OreShadow$Chunk", true, ml);
      SaveFileReader.CustomChunk w = (SaveFileReader.CustomChunk) clsChunk.getDeclaredConstructor().newInstance();
      // 【用户 2026-10-10 报"联机的时候客户端不能合体钻头"】阴影块必须进**入服世界流**：
      // 原版 NetworkIO.writeWorld 只带 writeNet()==true 的自定义块（见 SaveVersion.writeCustomChunks）。
      // 以前是 false（靠 PlayerJoin 那张包补发），可那张包在世界数据发完的同一瞬间就发出去了，
      // 客户端还没读完世界流 → receiveZone 里 world.tile(...) 拿不到东西 → 整片阴影丢掉。
      check("阴影块要进联机入服世界流（writeNet=true）", w.writeNet());
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      w.write(new DataOutputStream(bos));
      SaveFileReader.CustomChunk rd = (SaveFileReader.CustomChunk) clsChunk.getDeclaredConstructor().newInstance();
      rd.read(new DataInputStream(new ByteArrayInputStream(bos.toByteArray())));
      System.out.println("[SD] 阴影块 " + bos.size() + " 字节，往返后 " + size() + " 格（写前 " + marked + "）");
      check("阴影存档块往返后格数一致", size() == marked && marked > 0);

      // ---------- G：联机同步包（分块 + 整片替换） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(60, 70, 84, 79); // 25x10 = 250 格 → 会分成两块（syncChunk=200）
      int zoneSize = size();
      callStatic(clsShadow, "clear", null);
      check("清空后本机没有阴影（" + size() + "）", size() == 0);
      Class<?> clsPkt = Class.forName("combine.production.OreShadowPacket", true, ml);
      java.lang.reflect.Method recv = clsShadow.getDeclaredMethod("receiveZone", clsPkt);
      recv.setAccessible(true);
      java.lang.reflect.Method writeM = clsPkt.getMethod("write", arc.util.io.Writes.class);
      java.lang.reflect.Method readM = clsPkt.getMethod("read", arc.util.io.Reads.class);
      int chunk = 200, chunks = (zoneSize + chunk - 1) / chunk;
      for (int i = 0; i < chunks; i++) {
        int from = i * chunk, to = Math.min(zoneSize, from + chunk);
        int[] zs = new int[to - from];
        for (int k = from; k < to; k++) {
          int idx = k;
          zs[k - from] = arc.math.geom.Point2.pack(60 + idx % 25, 70 + idx / 25);
        }
        Object pkt = clsPkt.getDeclaredConstructor().newInstance();
        setField(pkt, "total", zoneSize);
        setField(pkt, "index", i);
        setField(pkt, "zone", zs);
        // 先真的序列化/反序列化一遍（验证 write/read），再交给接收端
        ByteArrayOutputStream pb = new ByteArrayOutputStream();
        writeM.invoke(pkt, new arc.util.io.Writes(new DataOutputStream(pb)));
        Object back = clsPkt.getDeclaredConstructor().newInstance();
        readM.invoke(back, new arc.util.io.Reads(new DataInputStream(new ByteArrayInputStream(pb.toByteArray()))));
        recv.invoke(null, back);
      }
      System.out.println("[SD] 联机同步包：本机 " + zoneSize + " 格 → 分 " + chunks + " 块 → 重组后 " + size() + " 格");
      check("联机同步包分块重组后格数一致（" + size() + "）", size() == zoneSize);
      mindustry.entities.units.BuildPlan p2 = new mindustry.entities.units.BuildPlan(60, 70, 0, drill);
      onNewPlan.invoke(drill, p2);
      check("同步回来的阴影照样能把钻头压成 1x1（" + (p2.block == null ? "null" : p2.block.name) + "）",
          p2.block == small);

      // ---------- H：输出 —— 区域里/边界上都要能出货（用户报的"阴影的物品输出不正常"） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(60, 70, 64, 72); // 5x3 区域
      Building dOut = place(small, 60, 70);
      Block conveyor = Vars.content.block("conveyor");
      Building near = place(conveyor, 61, 70);      // 区域里、紧挨着钻头
      Building inside = place(conveyor, 63, 71);    // 区域里、不挨着钻头
      Building border = place(conveyor, 65, 70);    // 区域外、贴着边界
      int sum0 = dOut.items.total() + near.items.total() + inside.items.total() + border.items.total();
      run(4000);
      int sum1 = dOut.items.total() + near.items.total() + inside.items.total() + border.items.total();
      System.out.println("[SD] 物品守恒检查：4000 tick 合计 " + sum0 + " → " + sum1
          + "（增量 " + (sum1 - sum0) + "）");
      System.out.println("[SD] 出货：紧挨钻头=" + (near == null ? -1 : near.items.total())
          + " 区域里=" + (inside == null ? -1 : inside.items.total())
          + " 区域外=" + (border == null ? -1 : border.items.total())
          + "（钻头池=" + (dOut == null ? -1 : dOut.items.total()) + "）");
      System.out.println("[SD] 出货：紧挨钻头=" + (near == null ? -1 : near.items.total())
          + " 区域里=" + (inside == null ? -1 : inside.items.total())
          + " 区域外=" + (border == null ? -1 : border.items.total())
          + "（钻头池=" + (dOut == null ? -1 : dOut.items.total()) + "）");
      check("区域里紧挨钻头的传送带能收到", near != null && near.items.total() > 0);
      check("区域里（不挨着钻头）的传送带能收到", inside != null && inside.items.total() > 0);
      check("区域外的传送带能收到", border != null && border.items.total() > 0);

      // ---------- J：钻头只挖"自己踩着的那一格"；想两种矿就在两种矿上各摆一台 ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.stone);
      floor(60, 70, 62, 70, Blocks.oreCopper);   // 3 格铜
      floor(63, 70, 63, 70, Blocks.oreLead);     // 1 格铅
      mark(60, 70, 63, 70);
      Building onCu = place(small, 60, 70);      // 踩在铜上
      Building onPb = place(small, 63, 70);      // 踩在铅上
      Building sink = place(Vars.content.block("container"), 64, 70); // 占 64..65，贴着区域最后 (63,70)
      run(20);
      int beforeCu = sink.items.get(Items.copper), beforePb = sink.items.get(Items.lead);
      run(3000);
      int cu = sink.items.get(Items.copper) - beforeCu, pb = sink.items.get(Items.lead) - beforePb;
      Object cuItems = fieldObj(onCu, "siteItems"), pbItems = fieldObj(onPb, "siteItems");
      int cuN = cuItems instanceof Seq<?> s1 ? s1.size : -1;
      int pbN = pbItems instanceof Seq<?> s2 ? s2.size : -1;
      System.out.println("[SD] 站位口径：踩铜那台矿种数=" + cuN + " 踩铅那台=" + pbN
          + "；容器里 铜 +" + cu + " 铅 +" + pb);
      check("踩铜的钻头只认铜（矿种数=" + cuN + "）", cuN == 1);
      check("踩铅的钻头只认铅（矿种数=" + pbN + "）", pbN == 1);
      check("站里两种矿都产出来了（铜 +" + cu + " / 铅 +" + pb + "）", cu > 0 && pb > 0);

      // display：【用户 2026-10-10 改成按矿分组】面板里每台只报**自己那一组**（自己那种矿）的挖速：
      // 踩铜那台只报铜、踩铅那台只报铅（以前一片阴影一组时两台的面板里两种矿都有）
      try {
        var rates = new arc.struct.ObjectFloatMap<mindustry.type.Item>();
        var gm = onCu.getClass().getMethod("groupDrillRates", arc.struct.ObjectFloatMap.class);
        gm.setAccessible(true);
        gm.invoke(onCu, rates);
        float cuR = rates.get(Items.copper, 0f), pbR = rates.get(Items.lead, 0f);
        var ratesPb = new arc.struct.ObjectFloatMap<mindustry.type.Item>();
        gm.invoke(onPb, ratesPb);
        float pbR2 = ratesPb.get(Items.lead, 0f);
        System.out.println("[SD] 面板挖速：踩铜那台 铜=" + cuR + "/s 铅=" + pbR + "/s（共 " + rates.size
            + " 种）；踩铅那台 铅=" + pbR2 + "/s（共 " + ratesPb.size + " 种）");
        check("display：踩铜那台的铜挖速有（" + cuR + "）", cuR > 0.0001f);
        check("display：踩铜那台不报铅（按矿分组后各报各的，" + pbR + "）", pbR <= 0.0001f);
        check("display：踩铅那台报铅（" + pbR2 + "）", pbR2 > 0.0001f);
      } catch (Throwable t) {
        System.out.println("[SD] 面板挖速检查异常: " + t);
        check("面板挖速检查能跑起来", false);
      }

      // ---------- J2：一片阴影上"同矿共池、异矿不共池；但异矿挨在一起还是组合"（用户 2026-10-10 微调） ----------
      // 分组口径：**挨在一起（直接相邻 / 隔节点-连接器连上）的钻头永远并成一组**（哪怕矿不同）；
      // 不挨着的只有**挖同一种矿**才并。所以一片阴影里可能既有铜又有铅，但"另一种矿又离得远"的要自成一组。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.stone);
      // 整排都是矿，阴影才连成一片（阴影只标记有矿的格子）
      floor(60, 70, 67, 70, Blocks.oreCopper);
      floor(62, 70, 62, 70, Blocks.oreLead);   // (62) 铅：紧挨着 (61) 那台铜钻头 → 异矿也要并
      floor(64, 70, 64, 70, Blocks.oreLead);   // (64) 铅：不挨着，但和 (62) 同矿 → 也要并
      floor(66, 70, 66, 70, Blocks.oreCopper); // (66) 铜：不挨着，但同矿 → 也要并
      floor(68, 70, 68, 70, Blocks.oreCoal);   // 煤（异矿、又不挨着 → 自成一组；机械钻头挖不动，用气动钻头）
      Block coalDrill = Vars.content.block("shadow-pneumatic-drill");
      mark(60, 70, 68, 70);
      Building cuA = place(small, 60, 70);
      Building cuB = place(small, 61, 70);
      Building pbC = place(small, 62, 70);
      Building pbD = place(small, 64, 70);
      Building cuE = place(small, 66, 70);
      Building coalF = coalDrill == null ? null : place(coalDrill, 68, 70);
      run(30);
      int gA = groupSize(cuA), gP = groupSize(pbC), gP2 = groupSize(pbD), gE = groupSize(cuE);
      int gF = coalF == null ? -1 : groupSize(coalF);
      System.out.println("[SD] 分组：同一组=" + gA + " 台（铜/铜/铅挨着/铅/铜），孤立的煤=" + gF + " 台");
      check("同矿的两台并成一组（" + gA + "）", gA == 5 && gE == 5);
      check("异矿但挨着的那台也并进来（铅 " + gP + "）", gP == 5);
      check("同矿不挨着的那台也并进来（铅 " + gP2 + "）", gP2 == 5);
      check("异矿又不挨着的自成一组（煤 " + gF + "，方块=" + (coalDrill == null ? "null" : coalDrill.name) + "）",
          coalF != null && gF == 1);
      check("同组共用一口池、另一组不共用",
          cuA.items == cuB.items && cuA.items == pbC.items && cuA.items == cuE.items
              && (coalF == null || cuA.items != coalF.items));
      run(3000);
      int cuCu = cuA.items.get(Items.copper), cuPb = cuA.items.get(Items.lead);
      int coalN = coalF == null ? -1 : coalF.items.get(Items.coal);
      int coalCu = coalF == null ? -1 : coalF.items.get(Items.copper);
      System.out.println("[SD] 分组后的池子：大组 copper=" + cuCu + " lead=" + cuPb
          + "；煤那组 coal=" + coalN + " copper=" + coalCu);
      check("挨着/同矿的那一组铜铅进同一口池（copper=" + cuCu + " lead=" + cuPb + "）", cuCu > 0 && cuPb > 0);
      check("另一组只有自己那种矿（coal=" + coalN + " copper=" + coalCu + "）", coalN > 0 && coalCu == 0);

      // ---------- J3：容器并入共享池后，不能再用钻头自己的小容量判定"全满" ----------
      Building comboSink = place(Vars.content.block("container"), 70, 70);
      if (comboSink != null) {
        comboSink.items = cuA.items;
        comboSink.liquids = cuA.liquids;
        int oldCap = fieldInt(cuA, "comboTotalItemCap");
        int containerCap = Math.max(comboSink.block.itemCapacity, 1);
        cuA.items.clear();
        cuA.items.add(Items.copper, Math.max(oldCap, 1));
        setField(cuA, "itemCapCheckAt", 0f);
        int leadBefore = cuA.items.get(Items.lead);
        run(1200);
        int newCap = fieldInt(cuA, "comboTotalItemCap");
        int leadAfter = cuA.items.get(Items.lead);
        float leadSpeed = ((Number) fieldObj(pbD, "lastDrillSpeed")).floatValue();
        System.out.println("[SD] 容器共享池：旧上限=" + oldCap + " 新上限=" + newCap
            + "（容器=" + containerCap + "）铜=" + cuA.items.get(Items.copper)
            + " 铅 " + leadBefore + "→" + leadAfter + " 钻速=" + leadSpeed);
        check("共享池容量把容器也算进去（" + oldCap + " → " + newCap + "）",
            newCap >= oldCap + containerCap);
        check("一种矿物接近旧上限时，另一种矿仍在继续产出",
            leadAfter > leadBefore && leadSpeed > 0f);
      } else {
        check("混合矿容器用例能放下容器", false);
      }

      // ---------- K：中心矿物色块 = 自己踩着的那一格（不是区域主导矿） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.stone);
      floor(60, 70, 61, 71, Blocks.oreCopper); // 区域里 4 格铜（主导）
      floor(62, 70, 62, 70, Blocks.oreLead);   // 区域里 1 格铅
      mark(60, 70, 62, 71);
      Building dkPb = place(small, 62, 70);    // 踩在铅上，但区域主导是铜
      run(30);
      Object dispPb = fieldObj(dkPb, "displayOre");
      String dnPb = dispPb instanceof mindustry.type.Item it ? it.name : String.valueOf(dispPb);
      Object domPb = fieldObj(dkPb, "dominantItem");
      String domPbName = domPb instanceof mindustry.type.Item it2 ? it2.name : String.valueOf(domPb);
      System.out.println("[SD] 踩铅的压格钻头：displayOre=" + dnPb + " 它挖的矿=" + domPbName);
      check("中心画的是自己踩着的铅（" + dnPb + "）", dispPb == Items.lead);
      check("挖的也是铅（" + domPbName + "）", domPb == Items.lead);

      // ---------- I：点哪落哪（用户 2026-10-10 报"放置位置和点击位置不一样"） ----------
      // 以前：地基压到阴影就算合法，落点由 OreShadow.freeSpotFor 挪到最近的空位 —— 点 A 出 B。
      // 现在：只有"点到的这一格自己在阴影里、而且是空的"才合法，落点就是这一格；
      //       点到已被占的格子 = 不放（不再自动挪走）。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(60, 70, 62, 72); // 3x3 = 9 格
      place(small, 62, 72); // 先占掉一格
      run(3);
      boolean vpFree = mindustry.world.Build.validPlace(drill, Team.sharded, 61, 71, 0, true, false);
      check("点在阴影空位上合法（validPlace=" + vpFree + "）", vpFree);
      mindustry.entities.units.BuildPlan aim = new mindustry.entities.units.BuildPlan(61, 71, 0, drill);
      onNewPlan.invoke(drill, aim);
      System.out.println("[SD] 点(61,71) → 落点(" + aim.x + "," + aim.y + ") 方块="
          + (aim.block == null ? "null" : aim.block.name));
      check("点在阴影空位上：位置不动、只换成压格版本（" + aim.x + "," + aim.y + "）",
          aim.block == small && aim.x == 61 && aim.y == 71);
      boolean vpOccupied = mindustry.world.Build.validPlace(drill, Team.sharded, 62, 72, 0, true, false);
      System.out.println("[SD] 点在已被占的阴影格 (62,72)：validPlace=" + vpOccupied);
      // 【用户 2026-10-11 报"合体钻头不能覆盖新钻头"】64,72 那格上是**本队自己的一台压格钻头** →
      // 允许"盖新的"（落地会把老钻头顶掉），所以这里 validPlace 应当是 true；落点依旧就是这一格。
      check("点在本队已有钻头的阴影格上：允许盖新的（validPlace=" + vpOccupied + "）", vpOccupied);
      mindustry.entities.units.BuildPlan occupied = new mindustry.entities.units.BuildPlan(62, 72, 0, drill);
      onNewPlan.invoke(drill, occupied);
      check("压在已有钻头上的计划换成压格版本（要顶掉老钻头）", occupied.block == small);
      // 反面：这一格上是**别的方块**（传送带）时，仍然不许把钻头压上去
      Building beltNope = place(Vars.content.block("conveyor"), 60, 72);
      run(2);
      boolean vpBelt = mindustry.world.Build.validPlace(drill, Team.sharded, 60, 72, 0, true, false);
      System.out.println("[SD] 点在阴影里那格传送带 (60,72)：validPlace=" + vpBelt + "（对照 build="
          + (beltNope == null ? "null" : beltNope.block.name) + "）");
      check("阴影上别的方块（传送带）仍然不许被钻头顶掉（validPlace=" + vpBelt + "）", !vpBelt);
      Vars.world.tile(60, 72).setBlock(Blocks.air);
      run(2);

      // 把 3x3 区域塞满 → 再点就不允许了（每一格都被占）
      for (int y = 70; y <= 72; y++)
        for (int x = 60; x <= 62; x++)
          if (Vars.world.tile(x, y).build == null)
            place(small, x, y);
      run(3);
      boolean vpFull = mindustry.world.Build.validPlace(drill, Team.sharded, 61, 71, 0, true, false);
      System.out.println("[SD] 区域塞满后再点：validPlace=" + vpFull);
      // 【用户 2026-10-11】塞满的是**本队自己的压格钻头** → 允许"盖新的"（顶掉这一格老的那台），
      // 所以这里 validPlace=true；不许被顶掉的是别的方块（上面那条传送带的反面校验）。
      check("区域内全是本队钻头时仍可覆盖（validPlace=" + vpFull + "）", vpFull);

      // ---------- I2：放置判据也要按 1x1 算（用户 2026-10-10 报"预设变 1x1 了、canplace 还是原尺寸"） ----------
      // 原来那一版：玩家手里拿的还是原钻头（size×size），原版 Build.validPlaceIgnoreUnits 按 block.size
      // 逐格判 —— 地基里只要有一格被别的钻头/传送带压着，这一份计划就被原版丢掉（预设画成 1x1 却"放不下去"）。
      // 现在：计划一进客户端的计划队列（handlePlacementLine / 每帧兜底）就换成真正 1x1 的压格版本。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(70, 70, 72, 72);                    // 3x3 阴影
      // 地基里先摆一台传送带（钻头本来就要贴着传送带出货）：原尺寸的判据会把这一格当成"要顶掉的东西"，
      // 而 1x1 的压格钻头根本不占这一格。用"旁边再放一台压格钻头"做对照是不行的 ——
      // 原版 canReplace 里有一条"同一组、更大的方块可以顶掉更小的"，2x2 钻头顶 1x1 钻头本来就合法。
      Building occupiedBy = place(Vars.content.block("conveyor"), 71, 70);
      run(3);
      boolean vpBigNext = mindustry.world.Build.validPlace(drill, Team.sharded, 70, 70, 0, true, false);
      System.out.println("[SD] 原尺寸判据：地基里那格是传送带时放 (70,70) → validPlace=" + vpBigNext);
      check("原尺寸判据会因为地基里那格传送带而拒绝（" + vpBigNext + "）", !vpBigNext);

      var handleLine = clsDrill.getMethod("handlePlacementLine", arc.struct.Seq.class);
      mindustry.entities.units.BuildPlan pLine = new mindustry.entities.units.BuildPlan(70, 70, 0, drill);
      arc.struct.Seq<mindustry.entities.units.BuildPlan> line = new arc.struct.Seq<>();
      line.add(pLine);
      handleLine.invoke(drill, line);
      boolean vpShrunk = mindustry.world.Build.validPlace(pLine.block, Team.sharded, pLine.x, pLine.y, 0, true, false);
      System.out.println("[SD] 压格后同一格：plan.block=" + (pLine.block == null ? "null" : pLine.block.name)
          + " validPlace=" + vpShrunk);
      check("阴影上的计划被换成 1x1 压格版本（" + (pLine.block == null ? "null" : pLine.block.name) + "）",
          pLine.block == small);
      check("换成 1x1 后同一格判据放行（validPlace=" + vpShrunk + "）", vpShrunk);

      // 阴影外的计划不换（照原版 2x2 走）；压在别的东西上面的计划也不换（交给原版判非法）
      arc.struct.Seq<mindustry.entities.units.BuildPlan> others = new arc.struct.Seq<>();
      mindustry.entities.units.BuildPlan pOut = new mindustry.entities.units.BuildPlan(80, 60, 0, drill);
      mindustry.entities.units.BuildPlan pOn = new mindustry.entities.units.BuildPlan(71, 70, 0, drill);
      others.add(pOut);
      others.add(pOn);
      handleLine.invoke(drill, others);
      System.out.println("[SD] 阴影外 plan=" + (pOut.block == null ? "null" : pOut.block.name)
          + "；压已被占格子的 plan=" + (pOn.block == null ? "null" : pOn.block.name));
      check("阴影外的计划不压格（还是原钻头）", pOut.block == drill);
      check("已被占的那格不压格（交给原版判非法）",
          pOn.block == drill && occupiedBy != null && Vars.world.tile(71, 70).build != null);

      // 手机那条路（预设存在 selectPlans 里，不经过 updateLine）：每帧兜底入口也要换
      arc.struct.Seq<mindustry.entities.units.BuildPlan> lazy = new arc.struct.Seq<>();
      mindustry.entities.units.BuildPlan pLazy = new mindustry.entities.units.BuildPlan(72, 72, 0, drill);
      lazy.add(pLazy);
      callStatic(clsDrill, "shrinkSitePlans", new Class<?>[] { arc.struct.Seq.class }, lazy);
      System.out.println("[SD] 每帧兜底入口：plan.block=" + (pLazy.block == null ? "null" : pLazy.block.name));
      check("每帧兜底入口也把阴影上的计划换成 1x1（手机预设那条路）", pLazy.block == small);

      // ---------- I3：阴影上连续拖拽按 1x1 铺（用户 2026-10-10 报"连续拖拽放置还是按原来大小算"） ----------
      // 原版给多格方块铺线是**按 size×size 跳着放的**（InputHandler.iterateLine 里用 block.size 的
      // 矩形判重）：2x2 的钻头拖过阴影只会每隔一格落一台。现在整条路径都在阴影里 → 按路径每一格一台 1x1 重建。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      int rx = 74, ry = 70;
      mark(rx, ry, rx + 4, ry); // 5 格阴影
      arc.struct.Seq<arc.math.geom.Point2> dragPath = new arc.struct.Seq<>();
      for (int i = 0; i < 5; i++)
        dragPath.add(new arc.math.geom.Point2(rx + i, ry));
      var changePath = clsDrill.getMethod("changePlacementPath", arc.struct.Seq.class, int.class, boolean.class);
      changePath.invoke(drill, dragPath, 0, false);
      arc.struct.Seq<mindustry.entities.units.BuildPlan> dragPlans = new arc.struct.Seq<>();
      // 原版那一串：2x2 的钻头只会落在第 0、2 格上（跳着放）
      dragPlans.add(new mindustry.entities.units.BuildPlan(rx, ry, 0, drill, null));
      dragPlans.add(new mindustry.entities.units.BuildPlan(rx + 2, ry, 0, drill, null));
      handleLine.invoke(drill, dragPlans);
      int shrunkDrag = 0;
      int scaleOk = 0;
      boolean dragPositionsOk = dragPlans.size == 5;
      for (int i = 0; i < dragPlans.size; i++) {
        var p = dragPlans.get(i);
        if (p.block == small)
          shrunkDrag++;
        // 【用户 2026-10-10 报"拖拽的时候不显示预设"】Block.drawPlan 会把 Draw.scl 乘上 plan.animScale，
        // 而 BuildPlan 构造器把它初始化成 0（原版造计划时自己补 1f）→ 不补就像素缩到 0、虚影看不见。
        if (p.animScale == 1f)
          scaleOk++;
        if (p.x != rx + i || p.y != ry)
          dragPositionsOk = false;
      }
      System.out.println("[SD] 阴影上拖 5 格：原版 2 份 → 重建后 " + dragPlans.size
          + " 份（1x1 压格版本 " + shrunkDrag + " 份，animScale=1 的 " + scaleOk + " 份）");
      check("阴影上拖拽按路径每一格一台（" + dragPlans.size + "）", dragPlans.size == 5);
      check("铺出来的都是 1x1 压格版本（" + shrunkDrag + "/5）", shrunkDrag == 5);
      check("拖拽虚影的 animScale=1（不然缩放到 0、拖拽时看不见，" + scaleOk + "/5）", scaleOk == 5);
      check("落点就是路径上的那几格", dragPositionsOk);

      // ---------- I4：手机点按 —— 点到的这一格直接出 1x1 预设（用户 2026-10-11） ----------
      // 原版手机点按是"照手里这台 2x2 钻头造计划 + 2x2 判据"，阴影上经常当场判非法 → 连虚影都不出。
      // 现在手机上我们自己在**点到的这一格**补一份 1x1 压格钻头的预设。
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(rx, ry + 2, rx + 4, ry + 2); // 另一片 5 格阴影（用第二行，避免和上面那条线的状态打架）
      Seq<mindustry.entities.units.BuildPlan> tapPlans = new Seq<>();
      boolean tapAdded = (Boolean) callStatic(clsDrill, "addShadowPreset",
          new Class<?>[] { Seq.class, Tile.class, int.class, Block.class },
          tapPlans, Vars.world.tile(rx + 2, ry + 2), 0, small);
      boolean dupSkipped = !(Boolean) callStatic(clsDrill, "addShadowPreset",
          new Class<?>[] { Seq.class, Tile.class, int.class, Block.class },
          tapPlans, Vars.world.tile(rx + 2, ry + 2), 0, small);
      System.out.println("[SD] 手机点按预设：加进去=" + tapAdded + "，重复格跳过=" + dupSkipped
          + "，计划数=" + tapPlans.size + "，落点=" + (tapPlans.isEmpty() ? "-"
              : (tapPlans.first().x + "," + tapPlans.first().y))
          + "，方块=" + (tapPlans.isEmpty() || tapPlans.first().block == null ? "-" : tapPlans.first().block.name)
          + "，animScale=" + (tapPlans.isEmpty() ? "-" : tapPlans.first().animScale));
      check("手机点按：在点到的这一格出一份预设（" + tapPlans.size + " 份）",
          tapAdded && tapPlans.size == 1 && tapPlans.first().x == rx + 2 && tapPlans.first().y == ry + 2);
      check("手机点按：预设就是 1x1 压格版本（" + (tapPlans.isEmpty() || tapPlans.first().block == null ? "-"
          : tapPlans.first().block.name) + "）", !tapPlans.isEmpty() && tapPlans.first().block == small);
      check("手机点按：虚影 animScale=1（不然缩到 0 看不见）",
          !tapPlans.isEmpty() && tapPlans.first().animScale == 1f);
      check("同一格重复点不重复加（交给原版'再点一次=取消'）", dupSkipped);

      // 【用户 2026-10-12 报两遍的问题】点已放置预设旁边那格放新预设：原版会把**旁边那份老预设**当成
      // "同一格再点一次"删掉（有时还什么都不建）。这里锁住点按后的对账修复：
      var snapshotM = clsDrill.getMethod("snapshotPlans", Seq.class, clsDrill);
      var repairM = clsDrill.getMethod("repairTap", Seq.class, Seq.class, Tile.class, int.class, clsDrill,
          boolean.class);

      // 情形一（用户报的原现象）：老预设被删了、这次点按也没建出新计划
      Seq<mindustry.entities.units.BuildPlan> plans1 = new Seq<>();
      mindustry.entities.units.BuildPlan oldA = new mindustry.entities.units.BuildPlan(rx + 3, ry + 3, 0, small, null);
      plans1.add(oldA);
      Object snap1 = snapshotM.invoke(null, plans1, drill);
      plans1.clear(); // ← 原版这一下把老预设删了
      repairM.invoke(null, plans1, snap1, Vars.world.tile(rx + 2, ry + 2), 0, drill, true);
      System.out.println("[SD] 点按修复①：老预设(" + (rx + 3) + "," + (ry + 3) + ") + 新的(" + (rx + 2) + ","
          + (ry + 2) + ")，结果 " + plans1.size + " 份：" + describe(plans1, small));
      check("点按修复①：旁边被删掉的老预设补回来了（" + plans1.size + " 份）", plans1.size == 2);
      check("点按修复①：老预设还在原格 + 手指那一格也有一份",
          hasAt(plans1, rx + 3, ry + 3) && hasAt(plans1, rx + 2, ry + 2));

      // 情形二：原版这次建了新的（锚点偏一格），老预设也必须留着
      Seq<mindustry.entities.units.BuildPlan> plans2 = new Seq<>();
      plans2.add(new mindustry.entities.units.BuildPlan(rx + 3, ry + 3, 0, small, null));
      Object snap2 = snapshotM.invoke(null, plans2, drill);
      mindustry.entities.units.BuildPlan fresh = new mindustry.entities.units.BuildPlan(rx + 1, ry + 2, 0, drill, null);
      plans2.add(fresh);
      repairM.invoke(null, plans2, snap2, Vars.world.tile(rx + 2, ry + 2), 0, drill, true);
      System.out.println("[SD] 点按修复②：老预设 + 新计划(锚点偏一格) → " + plans2.size + " 份："
          + describe(plans2, small));
      check("点按修复②：新计划挪到手指那一格、老预设不动（" + plans2.size + " 份）",
          plans2.size == 2 && hasAt(plans2, rx + 3, ry + 3) && hasAt(plans2, rx + 2, ry + 2)
              && fresh.block == small && fresh.animScale == 1f);

      // 情形三：点在已有预设自己那一格 = 取消（删掉，不许又补回来；被连累删掉的老预设仍要补回来）
      Seq<mindustry.entities.units.BuildPlan> plans3 = new Seq<>();
      plans3.add(new mindustry.entities.units.BuildPlan(rx + 2, ry + 2, 0, small, null));
      plans3.add(new mindustry.entities.units.BuildPlan(rx + 3, ry + 3, 0, small, null));
      Object snap3 = snapshotM.invoke(null, plans3, drill);
      plans3.clear(); // 原版把两份都删了
      repairM.invoke(null, plans3, snap3, Vars.world.tile(rx + 2, ry + 2), 0, drill, true);
      System.out.println("[SD] 点按修复③（取消）：结果 " + plans3.size + " 份：" + describe(plans3, small));
      check("点按修复③：点自己那格 = 取消（那格删掉），被连累的老预设补回来",
          plans3.size == 1 && !hasAt(plans3, rx + 2, ry + 2) && hasAt(plans3, rx + 3, ry + 3));

      // 情形三-2（用户 2026-10-15 报的"取消之后立刻又出现"）：手指那一格有预设，而原版这一下
      // **没删它**、按半格平移的锚点在旁边又新建了一份 —— 也必须按"取消"处理：
      // 预设删掉、误建的那份扔掉，不能原地留一份/多出一份。
      Seq<mindustry.entities.units.BuildPlan> plans3b = new Seq<>();
      plans3b.add(new mindustry.entities.units.BuildPlan(rx + 2, ry + 2, 0, small, null));
      Object snap3b = snapshotM.invoke(null, plans3b, drill);
      // 原版：没动这一份，反而在旁边一格建了一份"手里那台 2x2 钻头"的新计划
      plans3b.add(new mindustry.entities.units.BuildPlan(rx + 1, ry + 2, 0, drill, null));
      repairM.invoke(null, plans3b, snap3b, Vars.world.tile(rx + 2, ry + 2), 0, drill, true);
      System.out.println("[SD] 点按修复③-2（锚点偏一格的取消）：结果 " + plans3b.size + " 份："
          + describe(plans3b, small));
      check("点按修复③-2：手指那格有预设时，误建的也一起清掉（不留预设、不多出一份）",
          plans3b.isEmpty());

      // 情形四：点在阴影**外**（canPlaceHere=false）—— 不落新预设，但被连累删掉的老预设仍要补回来
      Seq<mindustry.entities.units.BuildPlan> plans4 = new Seq<>();
      plans4.add(new mindustry.entities.units.BuildPlan(rx + 3, ry + 3, 0, small, null));
      Object snap4 = snapshotM.invoke(null, plans4, drill);
      plans4.clear();
      repairM.invoke(null, plans4, snap4, Vars.world.tile(rx + 20, ry + 20), 0, drill, false);
      System.out.println("[SD] 点按修复④（阴影外）：结果 " + plans4.size + " 份：" + describe(plans4, small));
      check("点按修复④：阴影外点一下不落新预设，但被连累的老预设补回来",
          plans4.size == 1 && hasAt(plans4, rx + 3, ry + 3));

      // ---------- I5：允许"盖新钻头"（用户 2026-10-11 报"合体钻头不能覆盖新钻头"） ----------
      callStatic(clsShadow, "clear", null);
      clearArea();
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(rx + 6, ry + 4, rx + 8, ry + 4);
      place(small, rx + 7, ry + 4);                                       // 阴影上先有一台压格钻头
      place(Vars.content.block("conveyor"), rx + 8, ry + 4);              // 对照：别的方块
      run(5);
      boolean emptyOk = (Boolean) callStatic(clsDrill, "canPlaceVariantAt", new Class<?>[] { Tile.class },
          Vars.world.tile(rx + 6, ry + 4));
      boolean drillOk = (Boolean) callStatic(clsDrill, "canPlaceVariantAt", new Class<?>[] { Tile.class },
          Vars.world.tile(rx + 7, ry + 4));
      boolean otherNo = (Boolean) callStatic(clsDrill, "canPlaceVariantAt", new Class<?>[] { Tile.class },
          Vars.world.tile(rx + 8, ry + 4));
      System.out.println("[SD] 覆盖判定：空格=" + emptyOk + "，本队钻头=" + drillOk + "，别的方块=" + otherNo);
      check("覆盖判定：空格可以放（" + emptyOk + "）", emptyOk);
      check("覆盖判定：本队自己的钻头可以盖新的（" + drillOk + "）", drillOk);
      check("覆盖判定：别的方块（传送带）仍然拦住（" + otherNo + "）", !otherNo);
      mindustry.entities.units.BuildPlan pOnDrill = new mindustry.entities.units.BuildPlan(rx + 7, ry + 4, 0, drill,
          null);
      var shrinkM = clsDrill.getMethod("shrinkPlan", mindustry.entities.units.BuildPlan.class);
      Object swapped = shrinkM.invoke(drill, pOnDrill);
      System.out.println("[SD] 压在已有钻头上的计划：" + swapped + " → "
          + (pOnDrill.block == null ? "null" : pOnDrill.block.name));
      check("压在已有钻头上的计划照样换成压格版本（" + (pOnDrill.block == null ? "null" : pOnDrill.block.name) + "）",
          Boolean.TRUE.equals(swapped) && pOnDrill.block == small);

      // ---------- L：拆除压格钻头要退回原钻头的造价（用户 2026-10-10） ----------
      // 走原版完整链路：beginBreak 把这一格切成"正在拆"（ConstructBuild，current = 被拆的方块），
      // 再把进度推到 0 —— 原版这时候按 current.requirements × buildCostMultiplier ×
      // deconstructRefundMultiplier 往核心退料。以前压格版本的 requirements 是空的（0 造价），
      // 于是"放置不要钱、拆了也不退钱"；现在两边都跟着原钻头走。
      callStatic(clsShadow, "clear", null);
      clearArea();
      // 上面 clearArea 会把开头那台核心一起清掉（范围含 30,150），退款要往核心退料，这里补一台
      place(core, 30, 150);
      run(5);
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(90, 70, 94, 74);
      Building ref = place(small, 90, 70);
      run(5);
      check("拆除用例：压格钻头已摆好", ref != null && ref.block == small);
      {
        mindustry.type.ItemStack req0 = small.requirements[0];
        float rmul = Vars.state.rules.buildCostMultiplier * Vars.state.rules.deconstructRefundMultiplier;
        int expect = Math.round(req0.amount * rmul);
        mindustry.world.blocks.storage.CoreBlock.CoreBuild coreBuild = Team.sharded.data().core();
        int beforeRef = coreBuild == null ? -1 : coreBuild.items.get(req0.item);
        mindustry.world.Build.beginBreak(null, Team.sharded, 90, 70);
        Building mid = Vars.world.build(90, 70);
        String cur = mid instanceof mindustry.world.blocks.ConstructBlock.ConstructBuild cbb
            ? (cbb.current == null ? "null" : cbb.current.name)
            : "-";
        if (mid instanceof mindustry.world.blocks.ConstructBlock.ConstructBuild cbb) {
          mindustry.gen.Unit builder = mindustry.content.UnitTypes.poly.create(Team.sharded);
          builder.set(90 * 8f, 70 * 8f);
          for (int i = 0; i < 40 && Vars.world.build(90, 70) == cbb; i++)
            cbb.deconstruct(builder, coreBuild, 0.1f);
        }
        int afterRef = coreBuild == null ? -1 : coreBuild.items.get(req0.item);
        System.out.println("[SD] 拆除退款: 格子=" + (mid == null ? "null" : mid.getClass().getSimpleName())
            + " current=" + cur + "，" + req0.item.name + " 核心 " + beforeRef + " → " + afterRef
            + "（期望 +" + expect + "）");
        check("拆除压格钻头退还原钻头造价（" + req0.item.name + " +" + (afterRef - beforeRef) + "）",
            expect > 0 && afterRef - beforeRef == expect);
        Vars.world.tile(90, 70).setBlock(Blocks.air);
        run(3);
      }

      // ---------- M：地图区字节流必须自洽（用户 2026-10-11 报"地图里有合体钻头就进不去房间"） ----------
      // 原版写地图区 = 每格 1 字节 version + writeAll；读档按这个 version 决定读多少字段。
      // 压格钻头以前 version() 返回 0（它不在 comboToOriginal 里），可 write() 照样写 2 个 float ——
      // 读回来的比写出去的少 8 字节，整片地图区从此错位，联机入服 NetworkIO.loadWorld 直接
      // java.io.IOException: Could not skip bytes（Downlaods/last_log.txt 里那串
      // "Expected length: 16777216 / 1065353216" 就是把 float 当长度读了）。
      callStatic(clsShadow, "clear", null);
      clearArea();
      place(core, 30, 150);   // clearArea 会把核心一起清掉，存档/退料都要核心
      run(5);
      floor(40, 40, 110, 90, Blocks.oreCopper);
      mark(70, 70, 72, 70);
      Building sh1 = place(small, 70, 70);
      Building sh2 = place(small, 72, 70);
      run(8);
      int vanillaVer = drill.newBuilding().version();
      System.out.println("[SD] 压格钻头 version()=" + (sh1 == null ? -1 : sh1.version())
          + "（原版 " + drill.name + " = " + vanillaVer + "）");
      check("压格钻头摆好了 2 台（" + (sh1 == null ? "null" : sh1.block.name) + "）",
          sh1 != null && sh2 != null && sh1.block == small && sh2.block == small);
      check("地图区版本号 >= 1（" + (sh1 == null ? "?" : sh1.version())
          + "）：以前是 0 → 读档少读 8 字节 → 整片地图区错位",
          sh1 != null && sh1.version() >= 1 && sh1.version() == vanillaVer);

      // 真存档往返：联机入服走的也是"整张图 write → read"这条路（NetworkIO.loadWorld → SaveVersion.readMap）
      Fi file = Core.files.absolute("/tmp/cl/shadowdrill.msav");
      try {
        file.parent().mkdirs();
      } catch (Throwable ignored) {
      }
      int beforeCount = countBlocks(small);
      SaveIO.save(file);
      SaveIO.load(file);
      run(20);
      int afterCount = countBlocks(small);
      System.out.println("[SD] 存档 " + file.length() + " 字节，压格钻头 " + beforeCount + " → " + afterCount);
      check("存档往返：压格钻头数量不变（" + beforeCount + " → " + afterCount + "，读档没抛异常才算过）",
          beforeCount == 2 && afterCount == beforeCount);

      // 写出去多少字节，读档就要正好读完这么多（少读/多读都是错位）
      Building back = Vars.world.build(70, 70);
      int wrote = back == null ? -1 : mapBytes(back);
      int consumed = back == null ? -1 : readBackConsumed(back);
      System.out.println("[SD] 地图区读写：写出 " + wrote + " 字节，按 version 读回 " + consumed + " 字节");
      check("地图区读写对称（写 " + wrote + " = 读 " + consumed + "）", wrote > 0 && wrote == consumed);

      // ---------- N：**联机入服**走的那条路（用户日志里的崩点） ----------
      // 服务端 NetworkIO.writeWorld → 客户端 NetworkIO.loadWorld（里面就是 SaveVersion.readMap），
      // 日志里 `NetworkIO.loadWorld(NetworkIO.java:150)` → `SaveVersion.readMap` → `skipChunk`
      // 抛 "Could not skip bytes" 就是这条链。这里把整段世界流写进内存再读回来。
      try {
        if (Vars.player == null) {
          Player tester = Player.create();
          tester.id(0);
          tester.name = "tester";
          tester.locale = "en";
          tester.team(Team.sharded);
          Vars.player = tester;
        }
        ByteArrayOutputStream world = new ByteArrayOutputStream();
        NetworkIO.writeWorld(Vars.player, world);
        int worldBytes = world.size();
        NetworkIO.loadWorld(new DataInputStream(new ByteArrayInputStream(world.toByteArray())));
        run(20);
        int streamCount = countBlocks(small);
        System.out.println("[SD] 入服世界流 " + worldBytes + " 字节 → 读回来，压格钻头 " + streamCount + " 台");
        check("联机入服世界流往返：压格钻头还在（" + streamCount + " 台）", streamCount == 2);
      } catch (Throwable t) {
        System.out.println("[SD] 入服世界流往返失败: " + t);
        check("联机入服世界流往返", false);
      }

      System.out.println("[SD] RESULT " + (fail == 0 ? "ALL PASS" : (fail + " FAILED")) + " (pass=" + pass + ")");
      System.exit(fail == 0 ? 0 : 1);
    } catch (Throwable t) {
      t.printStackTrace();
      System.exit(2);
    }
  }
}
