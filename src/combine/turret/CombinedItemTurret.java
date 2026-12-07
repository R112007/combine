package combine.turret;

import combine.net.ComboNet;
import combine.util.ComboUi;
import combine.util.ComboReflect;
import java.util.LinkedHashMap;
import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.TextureRegion;
import arc.scene.ui.Image;
import arc.scene.ui.layout.Table;
import arc.struct.IntSet;
import arc.struct.ObjectIntMap;
import arc.struct.Queue;
import arc.struct.Seq;
import arc.util.Strings;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.content.Items;
import mindustry.ctype.UnlockableContent;
import mindustry.entities.bullet.BulletType;
import mindustry.game.EventType.Trigger;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Teamc;
import mindustry.graphics.Pal;
import mindustry.logic.LAccess;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.ui.Bar;
import mindustry.ui.MultiReqImage;
import mindustry.ui.ReqImage;
import mindustry.world.Block;
import mindustry.world.blocks.ItemSelection;
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.consumers.Consume;
import mindustry.world.consumers.ConsumeItemFilter;
import mindustry.world.modules.LiquidModule;

import static mindustry.Vars.*;

public class CombinedItemTurret extends ItemTurret {

  public boolean allowCrossTypeCombo = false;

  public CombinedItemTurret(String name) {
    super(name);
    buildType = CombinedItemTurretBuild::new;
    hasItems = true;
    sync = true;

  }

  /** 原版单体液体容量（组容量计算基准；liquidCapacity 本体抬高为 9999 假容量） */
  public float baseLiquidCapacity = 10f;

  @Override
  public void init() {
    super.init();
    // 【再登记一次】克隆体先 new 再 copyFields，配置表万一被原版的覆盖也不会丢；
    // configurable 保持 true（原版 ItemTurret 本来就是 true，弹药选择就靠它）
    configurable = true;
    config(Item.class, (CombinedItemTurretBuild tile, Item it) -> tile.selected = it);
    // 冷却液选择：**整组一起改**（液池是全组共用的一份，只改一台会被其余"自动"抢回去）
    config(Liquid.class, (CombinedItemTurretBuild tile, Liquid l) -> {
      for (CombinedItemTurretBuild m : tile.group())
        if (m != null)
          m.selectedCoolant = l;
    });
    configClear((CombinedItemTurretBuild tile) -> {
      tile.selected = null;
      tile.selectedCoolant = null;
    });
    // 原版 ItemTurret 的 ConsumeItemFilter 高亮 ammo.peek()。组合炮塔共享 ammo 队列后，
    // 队列顶部是全组第一发弹药，不一定是当前炮塔可用/选中的弹药，必须改成高亮 getAmmoContent()。
    replaceAmmoConsumer();
    conductivePower = true;
    configurable = true;
    config(Item.class, (CombinedItemTurretBuild tile, Item i) -> tile.selected = i);
    // 冷却液选择：和弹药选择一样走 config（联机同步）；null = 自动用池子里效果最好的
    // 冷却液选择：**整组一起改**（液池是全组共用的一份，只改一台会被其余"自动"抢回去）
    config(Liquid.class, (CombinedItemTurretBuild tile, Liquid l) -> {
      for (CombinedItemTurretBuild m : tile.group())
        if (m != null)
          m.selectedCoolant = l;
    });
    configClear((CombinedItemTurretBuild tile) -> {
      tile.selected = null;
      tile.selectedCoolant = null;
    });

    // FIX[liquid]: 与 CombinedLiquidTurret 同理——原版 transferLiquid 按"目标方块的
    // liquidCapacity"限流，共享冷却池总量超过单台容量后管道会算出负流量而彻底断流
    // （调用方是原版代码，炮塔侧无法拦截）。抬高为假容量，
    // 真实上限 = 组总容量（acceptLiquid 组容量 + handleLiquid 超量退回 + 每帧截断）。
    // 只在第一次 init 记录基础容量（内容加载器可能再次 init()，那时已是 9999 假容量）。
    if (ComboReflect.captureBaseLiquidCapOnce(this)) {
      baseLiquidCapacity = liquidCapacity;
    }
    liquidCapacity = 9999f;
    hasLiquids = true;
  }

  /** 用显示当前有效弹药的 Consumer 替换原版读取 ammo.peek() 的 Consumer。 */
  private void replaceAmmoConsumer() {
    if (consumers == null)
      return;

    Consume old = findConsumer((Consume c) -> c instanceof ConsumeItemFilter);
    if (!(old instanceof ConsumeItemFilter oldFilter))
      return;

    ConsumeItemFilter stable = new ConsumeItemFilter(i -> ammoTypes != null && ammoTypes.containsKey(i)) {
      @Override
      public void build(Building build, Table table) {
        MultiReqImage image = new MultiReqImage();
        content.items().each(i -> this.filter.get(i) && i.unlockedNow(), item -> image.add(
            new ReqImage(new Image(item.uiIcon), () -> {
              if (build instanceof CombinedItemTurretBuild it)
                return it.getAmmoContent() == item;
              return false;
            })));
        table.add(image).size(32f);
      }

      @Override
      public float efficiency(Building build) {
        if (build instanceof CombinedItemTurretBuild it) {
          Turret.AmmoEntry e = it.usableEntry();
          return e != null && (e.amount >= CombinedItemTurret.this.ammoPerShot || it.cheating()) ? 1f : 0f;
        }
        return super.efficiency(build);
      }

      @Override
      public void display(mindustry.world.meta.Stats stats) {
      }
    };

    stable.optional = oldFilter.optional;
    stable.booster = oldFilter.booster;
    stable.update = oldFilter.update;
    stable.multiplier = oldFilter.multiplier;
    replaceConsumerInstance(old, stable);
  }

  /** init() 已生成 consumers 数组，不能直接 removeConsumer；同步替换所有数组和 builder 中的实例。 */
  private void replaceConsumerInstance(Consume oldConsumer, Consume newConsumer) {
    for (int i = 0; i < consumeBuilder.size; i++) {
      if (consumeBuilder.get(i) == oldConsumer) {
        consumeBuilder.set(i, newConsumer);
        break;
      }
    }

    Consume[][] arrays = { consumers, optionalConsumers, nonOptionalConsumers, updateConsumers };
    for (Consume[] array : arrays) {
      if (array == null)
        continue;
      for (int i = 0; i < array.length; i++) {
        if (array[i] == oldConsumer)
          array[i] = newConsumer;
      }
    }
  }

  @Override
  public void setStats() {
    super.setStats();
    // liquidCapacity 已是 9999 假容量，统计面板显示真实单台容量
    stats.remove(mindustry.world.meta.Stat.liquidCapacity);
    if (hasLiquids)
      stats.add(mindustry.world.meta.Stat.liquidCapacity, baseLiquidCapacity,
          mindustry.world.meta.StatUnit.liquidUnits);
  }

  @Override
  public void setBars() {
    super.setBars();

    // 移除原版及历史版本注册的所有 ammo 前缀条目，避免任何同名残留。
    // 注意：这里会 removeBar（改 map），必须先拷一份 key 再遍历，
    // 否则边遍历边删会踩 arc 迭代器的 index 越界（原版 titan 炮台就必崩）。
    for (String barKey : barMap.keys().toSeq()) {
      if (barKey.startsWith("ammo"))
        removeBar(barKey);
    }

    // 原版那条「弹药」（stat.ammo）bar 的分母是**单台** maxAmmo，组合体十几台共享弹仓时
    // 会显示成几百 %（截图里那个"装填 104%"就是这么来的）。换成按组总量做分母。
    addBar("ammo-total", (CombinedItemTurretBuild e) -> new Bar(
        "stat.ammo",
        Pal.ammo,
        () -> Math.min(e.totalAmmo / Math.max(e.perItemCap(), 1f), 1f)));

    // 原版可能注册 "liquid" 或 "liquid-water"，先删除，避免和自定义液体条重复。
    for (String barKey : barMap.keys().toSeq()) {
      if (barKey.startsWith("liquid"))
        removeBar(barKey);
    }

    boolean usesLiquid = coolant != null;
    if (!usesLiquid && consumers != null) {
      for (Consume cons : consumers) {
        if (cons instanceof mindustry.world.consumers.ConsumeLiquidBase) {
          usesLiquid = true;
          break;
        }
      }
    }
    if (!usesLiquid) {
      removeBar("liquid");
    } else {
      addBar("liquid", (CombinedItemTurretBuild e) -> new Bar(
          () -> {
            Liquid cur = e.liquids == null ? null : e.liquids.current();
            float cap = Math.max(e.perLiquidCap(), 1f);
            return cur == null || e.liquids.get(cur) <= 0.001f
                ? "[lightgray]液体[]"
                : cur.localizedName + " " + Strings.fixed(e.liquids.get(cur), 1) + "/" + Strings.fixed(cap, 1);
          },
          () -> {
            Liquid cur = e.liquids == null ? null : e.liquids.current();
            return cur == null ? Pal.gray : (cur.barColor != null ? cur.barColor : cur.color);
          },
          () -> e.liquids == null ? 0f : e.liquids.currentAmount() / Math.max(e.perLiquidCap(), 1f)));
    }

    // 每种可用弹药只显示一条明细，避免“当前弹药总条 + 明细条”重复显示同一种弹药。
    for (Item i : ammoTypes.keys()) {
      final Item it = i;
      addBar("ammo-detail-" + i.name, (CombinedItemTurretBuild e) -> new Bar(
          () -> {
            Turret.AmmoEntry en = e.findEntry(it);
            return it.localizedName + " " + (en == null ? 0 : en.amount)
                + "/" + (int) e.perItemCap();
          },
          () -> it.color,
          () -> {
            Turret.AmmoEntry en = e.findEntry(it);
            return en == null ? 0f : en.amount / Math.max(e.perItemCap(), 1f);
          }));
    }
  }

  public class CombinedItemTurretBuild extends ItemTurretBuild implements combine.saves.ComboSaved {

    /** perItemCap() 的每-tick 缓存（组总弹容），避免收弹路径每次都遍历整组。 */
    public long comboAmmoCapTick = Long.MIN_VALUE;
    public float comboAmmoCapSum = 1f;
    /** 组内弹药归属查询缓存：每 tick 只遍历整组一次。 */
    public long comboAmmoLookupTick = Long.MIN_VALUE;
    public ItemTurret[] comboAmmoOwnerByItem = new ItemTurret[0];
    public Seq<Item> comboAmmoTypeCache = new Seq<>();
    /** 弹仓归一化每 tick 最多一次，别为每一发重新建表并扫整组。 */
    public long comboAmmoNormalizeTick = Long.MIN_VALUE;
    /** leader 批量从池子供弹时，尾端统一 sync 一次，避免每发都两轮遍历全组。 */
    public boolean comboBatchAmmoPull = false;

    /** 内容按组合体同步，但 peek()/any() 只返回本建筑当前可使用的弹药。 */
    private class DisplayAmmoSeq extends Seq<Turret.AmmoEntry> {
      @Override
      public Turret.AmmoEntry peek() {
        if (size == 0)
          throw new IllegalStateException("Array is empty.");
        Turret.AmmoEntry e = effectiveEntry();
        return e != null ? e : super.peek();
      }

      @Override
      public boolean any() {
        return usableEntry() != null;
      }
    }

    public CombinedItemTurretBuild() {
      ammo = new DisplayAmmoSeq();
    }

    public CombinedItemTurretBuild comboLeader;
    public Seq<CombinedItemTurretBuild> comboGroup = new Seq<>();
    public boolean comboDirty = true;

    public Item selected;

    public Item lastInput;

    /** 组总液体容量（rebuildCombo 时重算；<=0 = 尚未建组，perLiquidCap 回退单台基准） */
    public float comboTotalLiquidCap = 0f;

    public CombinedItemTurretBuild leader() {
      if (comboLeader != null && (!comboLeader.isValid() || comboLeader.tile == null)) {
        comboLeader = null;
        comboDirty = true; // FIX: 静默失联后必须允许重建组合
      }
      return comboLeader == null ? this : comboLeader;
    }

    public boolean isLeader() {
      return leader() == this;
    }

    public Seq<CombinedItemTurretBuild> group() {
      CombinedItemTurretBuild l = leader();
      if (l.comboGroup == null)
        l.comboGroup = new Seq<>();
      return l.comboGroup;
    }

    public float perItemCap() {
      // 装弹/收弹路径每次都要问组总弹容，原先每次都遍历整组 → 按 tick 缓存
      CombinedItemTurretBuild l = leader();
      if (l.comboAmmoCapTick != state.updateId) {
        l.comboAmmoCapTick = state.updateId;
        float total = 0f;
        for (CombinedItemTurretBuild b : l.group())
          if (b.isValid())
            total += ((Turret) b.block).maxAmmo;
        l.comboAmmoCapSum = Math.max(total, 1f);
      }
      return l.comboAmmoCapSum;
    }

    // FIX[liquid]: 组总容量 = 各成员 baseLiquidCapacity 之和
    // （block.liquidCapacity 已被 init() 抬成 9999 假容量，绝不能再累加它）。
    // 建组前回退单台基准，避免刚放置的一帧拒收。
    public float perLiquidCap() {
      if (comboTotalLiquidCap <= 0.001f)
        return Math.max(((CombinedItemTurret) block).baseLiquidCapacity, 0.001f);
      return Math.max(comboTotalLiquidCap, 0.001f);
    }

    @Override
    public boolean acceptLiquid(mindustry.gen.Building source, Liquid liquid) {
      if (!block.hasLiquids || liquid == null || liquids == null)
        return false;
      // 同一份共享模块里“目标加一份、源端再减一份”没有实际搬运；若仍返回 true，
      // dump/transfer 会把它当成功并反复重试，看起来就是无限接收液体。
      if (source != null && source.liquids == liquids)
        return false;
      if (!ComboReflect.groupConsumesLiquid(this, liquid))
        return false;
      // FIX: 共享液体池的接收上限用全组总容量, 而非单台 block.liquidCapacity
      return liquids.get(liquid) < perLiquidCap() - 0.0001f;
    }

    @Override
    public void handleLiquid(mindustry.gen.Building source, Liquid liquid, float amount) {
      if (amount <= 0.001f)
        return;
      // 组总容量上限，超量退回源端（源端被 9999 假容量骗过时会多送）
      float actual = Math.min(amount, Math.max(0f, perLiquidCap() - liquids.get(liquid)));
      if (actual > 0.001f)
        liquids.add(liquid, actual);
      float refund = amount - actual;
      if (refund > 0.001f && source != null && source.liquids != null && source.liquids != liquids)
        source.liquids.add(liquid, refund);
    }

    /** 组总容量截断（外部按 9999 假容量注入时会超容） */
    public void trimExcessLiquids(CombinedItemTurretBuild leader) {
      LiquidModule liq = leader.liquids;
      if (liq == null || leader.comboTotalLiquidCap <= 0.001f)
        return;
      float perCap = leader.perLiquidCap();
      for (Liquid l : content.liquids()) {
        float over = liq.get(l) - perCap;
        if (over > 0.001f)
          liq.remove(l, over);
      }
    }

    public Turret.AmmoEntry findEntry(Item item) {
      if (item == null)
        return null;
      for (Turret.AmmoEntry e : ammo) {
        if (((ItemTurret.ItemEntry) e).item == item)
          return e;
      }
      return null;
    }

    public int amountOf(Item item) {
      if (item == null || ammo == null)
        return 0;
      int total = 0;
      for (Turret.AmmoEntry e : ammo) {
        if (((ItemTurret.ItemEntry) e).item == item)
          total += e.amount;
      }
      return total;
    }

    public BulletType typeFor(Item item) {
      return item == null || ammoTypes == null ? null : ammoTypes.get(item);
    }

    public BulletType typeForEntry(Turret.AmmoEntry e) {
      return e instanceof ItemTurret.ItemEntry ie ? typeFor(ie.item) : null;
    }

    public boolean acceptsAmmo(Item item) {
      return item != null && ammoTypes != null && ammoTypes.containsKey(item);
    }

    public Turret.AmmoEntry effectiveEntry() {
      if (ammo == null || ammo.isEmpty())
        return null;
      // FIX: 只要 amount > 0 即允许使用；selected 耗尽后自动回退，不再返回 null 卡死
      if (selected != null && acceptsAmmo(selected)) {
        Turret.AmmoEntry e = findEntry(selected);
        if (e != null && e.amount > 0 && typeForEntry(e) != null)
          return e;
      }
      // 不再按 lastInput 自动改选，避免后输入的弹药抢占第一发选择的弹药。
      for (Turret.AmmoEntry e : ammo) {
        if (e == null || ((ItemTurret.ItemEntry) e).item == null || e.type() == null)
          continue;
        Item it = ((ItemTurret.ItemEntry) e).item;
        if (acceptsAmmo(it) && e.amount > 0)
          return e;
      }
      return null;
    }

    /**
     * 这一发**真正打得出去**的弹药条目：本塔能收（ammoTypes 里有这个物品）而且弹药类型非空。
     *
     * <p>存在的意义是同一条不变量只写一遍：原版 {@code TurretBuild} 里有三处会**无检查**解引用
     * {@code peekAmmo()} ——
     * {@code findEnemy()} 第一行 {@code var ammo = peekAmmo(); Sortf sort = ammo.unitSort…}、
     * {@code range()}、{@code canHeal()}；而 {@code updateTile()} 里"找目标 / 开火"整段套在
     * {@code if(hasAmmo())} 里。所以只要 {@code hasAmmo()} 为真而 {@code peekAmmo()} 为 null，
     * 就是用户报的那个崩溃：
     * <pre>java.lang.NullPointerException: Attempt to read from field
     * 'mindustry.entities.Units$Sortf mindustry.entities.bullet.BulletType.unitSort' on a null object reference
     *   at Turret$TurretBuild.findEnemy
     *   at Turret$TurretBuild.findTarget
     *   at Turret$TurretBuild.updateTile
     *   at combine.turret.CombinedItemTurret$CombinedItemTurretBuild.updateTile</pre>
     */
    public Turret.AmmoEntry usableEntry() {
      Turret.AmmoEntry e = effectiveEntry();
      if (!(e instanceof ItemTurret.ItemEntry ie) || ie.item == null)
        return null;
      if (!acceptsAmmo(ie.item) || typeForEntry(e) == null)
        return null;
      return e;
    }

    public void syncAmmo() {
      int total = 0;
      for (Turret.AmmoEntry e : ammo)
        total += e.amount;
      for (CombinedItemTurretBuild m : group())
        if (m.isValid())
          m.totalAmmo = total;
    }

    public void rebuildCombo() {
      Seq<CombinedItemTurretBuild> oldGroup = comboGroup != null ? new Seq<>(comboGroup) : new Seq<>();
      comboGroup = new Seq<>();
      comboGroup.add(this);
            // 分组 BFS 穿过组合节点/连接器：被节点连上 = 效果相当于直接组合（同 LinkWall 语义）
            for (Building b : ComboReflect.linkedReachable(this,
                    o -> o instanceof CombinedItemTurretBuild other && other.team == team && other.isValid(),
                    (cur, o) -> cur.block.getClass() == o.block.getClass()
                    || ((CombinedItemTurret) cur.block).allowCrossTypeCombo
                    || ((CombinedItemTurret) o.block).allowCrossTypeCombo)) {
                if (b != this)
                    comboGroup.add((CombinedItemTurretBuild) b);
            }
      CombinedItemTurretBuild newLeader = this;
      for (CombinedItemTurretBuild b : comboGroup)
        if (b.isValid() && b.pos() < newLeader.pos())
          newLeader = b;
      Seq<CombinedItemTurretBuild> newGroup = new Seq<>(comboGroup);

      // 组合前可能存在多个独立小组；必须先按“旧小组 leader”合并各自的弹药，
      // 否则新 leader 只会保留自己原小组的弹药，另一组供入的铜/石墨会消失。
      // 用 IdentityHashMap 保存旧小组 Leader，避免大组合体反复执行 Seq.contains 造成
      // O(n²) 扫描和 ArrayList/Seq 扩容分配，防止移动端 512MB 堆直接 OOM。
      java.util.IdentityHashMap<CombinedItemTurretBuild, Boolean> oldLeaders = new java.util.IdentityHashMap<>();
      LinkedHashMap<Item, Long> mergedTotals = new LinkedHashMap<>();
      for (CombinedItemTurretBuild b : newGroup) {
        if (!b.isValid())
          continue;
        CombinedItemTurretBuild oldLeader = b.leader();
        if (oldLeader == null || oldLeaders.containsKey(oldLeader))
          continue;
        oldLeaders.put(oldLeader, Boolean.TRUE);
        oldLeader.normalizeAmmoEntries();
        for (Turret.AmmoEntry e : oldLeader.ammo) {
          if (e == null || !(e instanceof ItemTurret.ItemEntry ie) || ie.item == null)
            continue;
          mergedTotals.merge(ie.item, (long) Math.max(0, e.amount), Long::sum);
        }
      }

      newLeader.comboGroup = newGroup;
      for (CombinedItemTurretBuild b : newGroup) {
        if (b.isValid()) {
          b.comboLeader = newLeader;
          b.comboGroup = newGroup;
          b.comboDirty = false;
        }
      }
      newLeader.comboLeader = null;
      newLeader.comboAmmoCapTick = Long.MIN_VALUE;
      newLeader.comboAmmoLookupTick = Long.MIN_VALUE;
      newLeader.comboAmmoNormalizeTick = Long.MIN_VALUE;

      // 【客户端不要动弹仓】弹仓是服务端权威数据：客户端的弹仓只能来自 block snapshot
      //（ItemTurret 把 ammo 写在 write()/read() 里，同步快照走同一套字节）。
      // 以前这里在客户端也"按本机算的容量合并/截断/复制给全组"：一重建分组就把快照读来的
      // 弹量按容量削掉、甚至 clear() 后再等下一份快照补回来 —— 用户报的
      //「客户端炮台会定时清空弹药、不供弹时又回到之前的弹药量、同时供弹还会把重合的那份吃掉」。
      if(!net.client()){
        newLeader.ammo.clear();
        int mergedCap = (int) Math.max(0, newLeader.perItemCap());
        for (java.util.Map.Entry<Item, Long> entry : mergedTotals.entrySet()) {
          int amount = (int) Math.min(mergedCap, entry.getValue());
          if (amount <= 0)
            continue;
          ItemTurret owner = newLeader.findOwnerBlock(entry.getKey());
          if (owner != null)
            newLeader.ammo.add(AmmoEntries.create(owner, entry.getKey(), amount));
        }

        for (CombinedItemTurretBuild b : newGroup) {
          if (b.isValid() && b != newLeader) {
            b.ammo.clear();
            b.ammo.addAll(newLeader.ammo);
            b.normalizeAmmoEntries();
          }
        }
        newLeader.syncAmmo();
      }else{
        // 客户端只把"每台的弹量显示"照快照原样汇总，不动数据
        newLeader.syncAmmo();
      }

      // FIX[liquid]: 组总液体容量 = 各成员 baseLiquidCapacity 之和
      float totalLiqCap = 0f;
      for (CombinedItemTurretBuild b : newGroup)
        if (b.isValid())
          totalLiqCap += ((CombinedItemTurret) b.block).baseLiquidCapacity;
      for (CombinedItemTurretBuild b : newGroup)
        if (b.isValid())
          b.comboTotalLiquidCap = totalLiqCap;

      // FIX[bug2]: 共享液体模块 (冷却液) — 合并入领导者模块后全组指向同一对象
      LiquidModule leaderLiquids = newLeader.liquids;
      for (CombinedItemTurretBuild b : newGroup) {
        if (!b.isValid() || b == newLeader || b.liquids == leaderLiquids)
          continue;
        for (Liquid liquid : content.liquids()) {
          float amt = b.liquids.get(liquid);
          if (amt > 0f)
            leaderLiquids.add(liquid, amt);
        }
        b.liquids = leaderLiquids;
      }

      trimExcessLiquids(newLeader);

      // 离组建筑归还独立液体模块, 避免继续读写共享池
      for (CombinedItemTurretBuild oldb : oldGroup) {
        if (oldb != this && oldb.isValid() && !newGroup.contains(oldb) && oldb.liquids == leaderLiquids)
          oldb.liquids = new LiquidModule();
      }

      for (CombinedItemTurretBuild old : oldGroup) {
        if (old != this && old.isValid() && !newGroup.contains(old)) {
          old.comboLeader = null;
          old.comboGroup = new Seq<>();
          old.comboDirty = true;
          old.comboTotalLiquidCap = 0f;
        }
      }
    }

    @Override
    public void created() {
      super.created();
      comboTotalLiquidCap = ((CombinedItemTurret) block).baseLiquidCapacity;
      comboDirty = true;
    }

    @Override
    public void onProximityUpdate() {
      super.onProximityUpdate();
      comboDirty = true;
      for (CombinedItemTurretBuild m : group())
        if (m.isValid())
          m.comboDirty = true;
    }

    @Override
    public void onRemoved() {
      Seq<CombinedItemTurretBuild> members = new Seq<>(group());
      boolean wasLeader = isLeader();
      if (!wasLeader) {

        ammo.clear();
        totalAmmo = 0;
      }
      if (wasLeader) {
        Seq<CombinedItemTurretBuild> survivors = new Seq<>();
        for (CombinedItemTurretBuild b : members)
          if (b != this && b.isValid())
            survivors.add(b);

        float[] caps = new float[survivors.size];
        float totalCap = 0f;
        for (int i = 0; i < survivors.size; i++) {
          caps[i] = ((Turret) survivors.get(i).block).maxAmmo;
          totalCap += caps[i];
        }
        Seq<Turret.AmmoEntry>[] newSeqs = new Seq[survivors.size];
        for (int i = 0; i < survivors.size; i++)
          newSeqs[i] = new Seq<>();
        if (totalCap > 0.001f) {
          for (Turret.AmmoEntry e : ammo) {
            Item item = ((ItemTurret.ItemEntry) e).item;
            int remaining = e.amount;
            int lastAccepting = -1;
            for (int i = 0; i < survivors.size; i++) {
              if (survivors.get(i).block instanceof ItemTurret it && it.ammoTypes != null
                  && it.ammoTypes.get(item) != null)
                lastAccepting = i;
            }
            for (int i = 0; i < survivors.size; i++) {
              if (!(survivors.get(i).block instanceof ItemTurret it) || it.ammoTypes == null
                  || it.ammoTypes.get(item) == null)
                continue;
              int share = (i == lastAccepting) ? remaining
                  : Math.round(e.amount * (caps[i] / totalCap));
              share = Math.min(share, remaining);
              if (share > 0) {
                newSeqs[i].add(AmmoEntries.create(it, item, share));
                remaining -= share;
              }
            }
          }
        }
        for (int i = 0; i < survivors.size; i++) {
          CombinedItemTurretBuild b = survivors.get(i);
          b.ammo.clear();
          b.ammo.addAll(newSeqs[i]);
          b.comboLeader = null;
          b.comboGroup = new Seq<>();
          b.comboDirty = true;
        }
        if (survivors.size > 0)
          survivors.first().syncAmmo();
      } else {
        CombinedItemTurretBuild l = leader();
        if (l != null && l.isValid() && l != this)
          l.comboDirty = true;
      }
      comboLeader = null;
      comboGroup = new Seq<>();
      comboDirty = false;
      super.onRemoved();
    }

    // ===== 弹药空值防护 (单副本, 全限定类型) =====
    @Override
    public boolean hasAmmo() {
      // FIX[NPE]: 原实现"任何条目有弹药即 true"，不校验是否本塔弹药——跨类型组合共享弹药时，
      // 邻塔弹药（如双管池顶的散裂 metaglass）会让 hasAmmo()==true 而 peekAmmo()
      // =effectiveEntry()==null，TurretBuild.findEnemy 第一行读 ammo.unitSort 直接 NPE。
      // 修复：换顶只考虑本塔可接受弹药，判定与 effectiveEntry()/peekAmmo() 严格一致。
      //
      // 【作弊模式漏网】上面那条修复只照顾了非作弊分支，`cheating()`（team.rules().cheat，
      // 作弊图/无敌模组/沙盒规则都会开）那条早退仍然写着"ammo 非空就算有弹药"：
      // 池子里只有邻塔弹药时 hasAmmo() 依旧为 true，peekAmmo() 依旧是 null → 同一个 NPE。
      // 现在两边共用 usableEntry()，不变量是 hasAmmo()==true ⇒ peekAmmo()!=null。
      if (ammo == null || !canConsume())
        return false;
      Turret.AmmoEntry e = usableEntry();
      if (e == null)
        return false;
      // 不调整共享弹药队列：两台炮塔若各自 swap，会让 ammo.peek() 在两塔之间来回变化，
      // 原版弹药显示读取 ammo.peek()，表现为当前弹药图标闪烁。
      // 作弊模式下不要求攒够一发（原版 ItemTurretBuild.hasAmmo 的 cheat 分支同理）
      return cheating() || e.amount >= ((Turret) block).ammoPerShot;
    }

    @Override
    public float ammoReloadMultiplier() {
      // 不读取 ammo.peek()：共享队列顶部由第一发输入决定，实际使用弹药由 effectiveEntry() 决定
      Turret.AmmoEntry e = effectiveEntry();
      return e == null || e.type() == null ? 1f : e.type().reloadMultiplier;
    }

    @Override
    public void updateTile() {
      // 关掉相邻自动组合（总开关 / 只保留超级组合）/ 不是玩家队伍：照常跑自己的逻辑 ——
      // 分组被 ComboTeams.playerTeam 挡成"只有自己"时 = 原版单机行为（见 ComboReflect.markSolo）。
      if (!combine.util.ComboTeams.playerTeam(team)) combine.util.ComboReflect.markSolo(this);
      if (isLeader() && comboDirty)
        rebuildCombo();
      // FIX[liquid]: 领导者每帧按组总容量截断共享池
      if (isLeader())
        trimExcessLiquids(leader());
      applyCoolantChoice();
      pullAmmoFromPool();
      super.updateTile();
    }

    /**
     * 兜底：原版 {@code findEnemy} 第一行就是 {@code peekAmmo().unitSort}（无检查）。
     * 万一 hasAmmo()/peekAmmo() 又不一致（别的模组改弹药池、旧存档的怪数据、对端快照…），
     * 宁可这一帧没有目标，也不能让整局游戏崩在 updateTile 里。
     */
    @Override
    protected mindustry.gen.Posc findEnemy(float range) {
      if (peekAmmo() == null)
        return null;
      return super.findEnemy(range);
    }

    /** 选定的冷却液（null = 自动用池子里效果最好的那种）。 */
    public Liquid selectedCoolant;

    /** 这个炮台能不能用这种液体当冷却液（按原版 consumeLiquid 的过滤条件）。 */
    public boolean acceptsCoolant(Liquid liquid) {
      if (liquid == null || coolant == null)
        return false;
      try {
        return coolant.consumes(liquid);
      } catch (Throwable t) {
        return false;
      }
    }

    /** 池子里现有的、本炮能用的冷却液（按液体 id 顺序）。 */
    public Seq<Liquid> presentCoolants() {
      Seq<Liquid> out = new Seq<>();
      if (liquids == null)
        return out;
      for (Liquid l : content.liquids())
        if (liquids.get(l) > 0.001f && acceptsCoolant(l))
          out.add(l);
      return out;
    }

    /**
     * 该用哪种冷却液：
     * · 选了就用选的（选的那种没货了自动回退到自动模式，不会卡住）；
     * · 没选（空选）→ 自动取池子里**效果最好**的（heatCapacity 最高，原版冷却速度就是乘它）。
     */
    public Liquid effectiveCoolant() {
      if (liquids == null)
        return null;
      // 以队长为准（整组共用一个池子，选择也该整组一致）
      CombinedItemTurretBuild lead0 = leader();
      Liquid sel = lead0 != null ? lead0.selectedCoolant : selectedCoolant;
      if (sel != null && acceptsCoolant(sel) && liquids.get(sel) > 0.001f)
        return sel;
      Liquid best = null;
      for (Liquid l : presentCoolants())
        if (best == null || l.heatCapacity > best.heatCapacity)
          best = l;
      return best;
    }

    /**
     * 把"当前冷却液"对齐到选定/自动挑出来的那种。
     *
     * 原版冷却（ReloadTurret.updateCooling / ConsumeLiquidFilter.getConsumed）先看
     * {@code liquids.current()}，所以池子里混了几种液体时，炮台会用到"最后被加进来的那种"
     * ——表现就是"混液体、冷却效果随机"（用户报的）。LiquidModule.add(l, 0) 只改 current，
     * 不动存量，正好用来把当前液体钉成我们挑的那种。
     */
    public void applyCoolantChoice() {
      if (coolant == null || liquids == null)
        return;
      try {
        Liquid want = effectiveCoolant();
        if (want != null && liquids.current() != want)
          liquids.add(want, 0f);
      } catch (Throwable ignored) {
      }
    }

    /** 每 tick 最多从池子里搬这么多弹药进炮塔（别一口气抽干，也别拖帧）。 */
    public static final int pullAmmoPerTick = 8;

    /**
     * 【仓库供弹】组合节点/连接器把**仓库和炮塔**接在一起时，池子里的弹药要真的进炮塔。
     *
     * 炮塔的弹药存在自己的 ammo 队列里，items 模块只当"共享池"用；而原版只有**贴着**的
     * 方块才会把货送进来。跨着节点/连接器连过来的仓库不会送货 ——
     * 于是面板上显示着池子里的数量、炮塔却打不出来（用户报的"物品不会真正进入炮台"）。
     * 这里每 tick 从池子里搬一点，逻辑和邻居送货完全一样（remove + handleItem），不凭空造货。
     */
    public void pullAmmoFromPool() {
      if (items == null || ammoTypes == null || ammoTypes.size == 0)
        return;
      // 客户端不生产弹药：它只是把服务端快照里的弹仓画出来（这里再"从池子里抓料变成弹药"
      // 会把快照数据和本机池子搅在一起，表现就是弹量忽上忽下、重合的那份被吃掉）
      if (net.client())
        return;
      // 整组只由 leader 抽一次。以前每台成员都抽，再通过 handleItem 把结果复制给全组，
      // 不同弹药越多，重复的 O(N²) 归一化/归属扫描越明显。
      CombinedItemTurretBuild groupLeader = leader();
      if (groupLeader != this)
        return;
      groupLeader.ensureAmmoLookupCache();
      // 注意用 perItemCap()（= 组内各台 maxAmmo 之和）而不是 maxAmmo：
      // maxAmmo 是原版**单台**的总弹仓上限，组合体十几台共享一个弹仓时
      // 用它当上限就会出现"仓库里 100+ 铜、炮塔只进 39，而每种弹药上限写着 400+"（用户报的）。
      if (totalAmmo >= perItemCap())
        return;
      try {
        // 【每种弹药都要分到额度】以前是按 ammoTypes 的顺序"谁先能装就一路装到本轮上限"，
        // 池子里铜一直有货，于是每 tick 的额度全被铜吃光，石墨/硅永远是 0 ——
        // 表现就是"只能进一种弹药"（用户截图里铜 32/450、石墨 0/450、硅 0/450）。
        // 现在把每 tick 的额度按弹药种类均分，几种弹药一起往里装。
        int typeCount = Math.max(groupLeader.comboAmmoTypeCache.size, 1);
        int perType = Math.max(2, pullAmmoPerTick / typeCount);
        groupLeader.comboBatchAmmoPull = true;
        for (Item item : groupLeader.comboAmmoTypeCache) {
          if (items.get(item) <= 0)
            continue;
          int guard = 0;
          while (guard++ < perType && items.get(item) > 0 && totalAmmo < perItemCap() && acceptItem(this, item)) {
            items.remove(item, 1);
            handleItem(this, item);
          }
        }
        groupLeader.comboBatchAmmoPull = false;
        groupLeader.syncAmmo();
        for (CombinedItemTurretBuild member : groupLeader.group())
          if (member.isValid())
            member.totalAmmo = groupLeader.totalAmmo;
      } catch (Throwable ignored) {
        groupLeader.comboBatchAmmoPull = false;
        // 供弹出问题不该把炮塔/游戏带崩，下一帧再试
      }
    }

    public ItemTurret findOwnerBlock(Item item) {
      return ownerFor(item);
    }

    /** 修复旧存档/异常同步产生的重复弹药条目，并把数量限制在组合体容量内。 */
    public void normalizeAmmoEntries() {
      if (ammo == null)
        return;
      // 客户端：弹仓是快照读来的显示数据，按本机算的容量"归一化"就等于把玩家的弹药吃掉
      if (net.client())
        return;

      LinkedHashMap<Item, Long> totals = new LinkedHashMap<>();
      for (Turret.AmmoEntry e : ammo) {
        if (e == null || !(e instanceof ItemTurret.ItemEntry ie) || ie.item == null)
          continue;
        totals.merge(ie.item, (long) Math.max(0, e.amount), Long::sum);
      }

      ammo.clear();
      int cap = (int) Math.max(0, perItemCap());
      for (java.util.Map.Entry<Item, Long> entry : totals.entrySet()) {
        int amount = (int) Math.min(cap, entry.getValue());
        if (amount <= 0)
          continue;
        ItemTurret owner = findOwnerBlock(entry.getKey());
        if (owner != null)
          ammo.add(AmmoEntries.create(owner, entry.getKey(), amount));
      }
      syncAmmo();
    }

    /** 同一 tick 内只归一化一次；后续 handleItem 直接追加/更新条目。 */
    public void ensureAmmoNormalized() {
      if (comboAmmoNormalizeTick == state.updateId)
        return;
      comboAmmoNormalizeTick = state.updateId;
      normalizeAmmoEntries();
    }

    /** 建立"物品 -> 能使用它的组员"和整组弹药种类并集，供本 tick 的供弹路径复用。 */
    public void ensureAmmoLookupCache() {
      if (comboAmmoLookupTick == state.updateId)
        return;
      comboAmmoLookupTick = state.updateId;
      int itemsN = Math.max(content.items().size, 1);
      if (comboAmmoOwnerByItem.length < itemsN)
        comboAmmoOwnerByItem = new ItemTurret[itemsN];
      else
        java.util.Arrays.fill(comboAmmoOwnerByItem, null);
      comboAmmoTypeCache.clear();
      for (CombinedItemTurretBuild member : group()) {
        if (member == null || !member.isValid() || !(member.block instanceof ItemTurret owner)
            || owner.ammoTypes == null)
          continue;
        for (Item item : owner.ammoTypes.keys()) {
          if (item == null || item.id >= comboAmmoOwnerByItem.length)
            continue;
          if (comboAmmoOwnerByItem[item.id] == null) {
            comboAmmoOwnerByItem[item.id] = owner;
            comboAmmoTypeCache.add(item);
          }
        }
      }
    }

    public ItemTurret ownerFor(Item item) {
      if (item == null || item.id < 0)
        return null;
      CombinedItemTurretBuild lead = leader();
      lead.ensureAmmoLookupCache();
      return item.id < lead.comboAmmoOwnerByItem.length ? lead.comboAmmoOwnerByItem[item.id] : null;
    }

    @Override
    public boolean acceptItem(Building source, Item item) {

      ItemTurret owner = ownerFor(item);
      if (owner == null)
        return false;
      float mult = owner.ammoTypes.get(item).ammoMultiplier;

      float cur = amountOf(item);
      return cur + mult <= perItemCap() + 0.001f;
    }

    @Override
    public void handleItem(Building source, Item item) {
      if (item == Items.pyratite)
        arc.Events.fire(Trigger.flameAmmo);

      ItemTurret owner = ownerFor(item);
      if (owner == null)
        return;
      BulletType type = owner.ammoTypes.get(item);
      if (type == null)
        return;

      CombinedItemTurretBuild lead = leader();
      lead.ensureAmmoNormalized();
      float room = lead.perItemCap() - lead.amountOf(item);
      int add = (int) type.ammoMultiplier;
      if (room < add)
        return;
      if (lead.totalAmmo == 0)
        arc.Events.fire(Trigger.resupplyTurret);

      CombinedItemTurretBuild ownerBuild = null;
      for (CombinedItemTurretBuild m : group()) {
        if (m.isValid() && m.block == owner) {
          ownerBuild = m;
          break;
        }
      }
      if (ownerBuild == null && block == owner)
        ownerBuild = this;

      Turret.AmmoEntry canonical = lead.findEntry(item);
      if (canonical != null) {
        canonical.amount += add;
      } else {
        canonical = AmmoEntries.create(owner, item, add);
        lead.ammo.add(canonical);
      }

      // 每台建筑持有自己的 Entry，但数量只以 leader 的 canonical Entry 为准，不能重复累加。
      for (CombinedItemTurretBuild m : group()) {
        if (!m.isValid())
          continue;
        Turret.AmmoEntry local = m.findEntry(item);
        if (local == null) {
          m.ammo.add(AmmoEntries.create(owner, item, canonical.amount));
        } else {
          local.amount = canonical.amount;
        }
      }

      if (ownerBuild != null && ownerBuild.selected == null && ownerBuild.acceptsAmmo(item))
        ownerBuild.selected = item;
      if (selected == null && acceptsAmmo(item))
        selected = item;

      lastInput = item;
      if (!lead.comboBatchAmmoPull) {
        lead.syncAmmo();
        for (CombinedItemTurretBuild m : group())
          if (m.isValid())
            m.totalAmmo = lead.totalAmmo;
      }
    }

    @Override
    public int acceptStack(Item item, int amount, Teamc source) {
      ItemTurret owner = ownerFor(item);
      if (owner == null)
        return 0;
      float mult = owner.ammoTypes.get(item).ammoMultiplier;

      float cur = amountOf(item);
      return Math.min(amount, (int) ((perItemCap() - cur) / mult));
    }

    @Override
    public void handleStack(Item item, int amount, Teamc source) {
      int accepted = Math.min(amount, acceptStack(item, amount, source));
      for (int i = 0; i < accepted; i++)
        handleItem(null, item);
    }

    @Override
    public BulletType useAmmo() {
      if (cheating())
        return peekAmmo();
      Turret.AmmoEntry selectedEntry = usableEntry();
      if (selectedEntry == null)
        return null;

      CombinedItemTurretBuild lead = leader();
      Item usedItem = ((ItemTurret.ItemEntry) selectedEntry).item;
      Turret.AmmoEntry canonical = lead.findEntry(usedItem);
      if (canonical == null)
        return null;

      BulletType result = typeForEntry(canonical);
      canonical.amount -= 1;
      boolean removed = canonical.amount <= 0;
      if (removed)
        lead.ammo.remove(canonical);
      lead.syncAmmo();

      for (CombinedItemTurretBuild m : group()) {
        if (!m.isValid())
          continue;
        Turret.AmmoEntry local = m.findEntry(usedItem);
        if (local != null) {
          if (removed)
            m.ammo.remove(local);
          else
            local.amount = canonical.amount;
        }
        m.totalAmmo = lead.totalAmmo;
      }
      return result;
    }

    @Override
    public @arc.util.Nullable BulletType peekAmmo() {
      // 与 hasAmmo() 共用同一个判定：hasAmmo()==true 时这里必须非 null（原版 findEnemy/range/canHeal
      // 都会直接解引用返回值）
      Turret.AmmoEntry e = usableEntry();
      return e == null ? null : typeForEntry(e);
    }

    @Override
    public UnlockableContent getAmmoContent() {
      Turret.AmmoEntry e = usableEntry();
      return e == null ? null : ((ItemTurret.ItemEntry) e).item;
    }

    @Override
    public Object senseObject(LAccess sensor) {
      if (sensor == LAccess.currentAmmoType)
        return getAmmoContent();
      return super.senseObject(sensor);
    }

    @Override
    public void buildConfiguration(Table table) {
      Seq<Item> present = new Seq<>();
      for (Turret.AmmoEntry e : ammo) {
        Item it = ((ItemTurret.ItemEntry) e).item;
        if (acceptsAmmo(it) && !present.contains(it))
          present.add(it);
      }
      if (present.size >= 2) {
        ItemSelection.buildTable(CombinedItemTurret.this, table, present,
            () -> selected, i -> configure(i));
      }

      // 冷却液选择：**和物品弹药选择用同一套 UI**（ItemSelection.buildTable）——
      // 图标按钮 + 选中的那个自带黄框（Styles.clearNoneTogglei 的 checked 背景），
      // 点已选中的那个 = 取消（回到"自动取效果最好的"）。
      // 这里列的是"这个炮台能用的所有冷却液"（不只是池子里现有的），
      // 这样就算想要的冷却液还没送过来也能先选好。
      Seq<Liquid> coolants = new Seq<>();
      for (Liquid l : content.liquids())
        if (acceptsCoolant(l) && !l.isHidden())
          coolants.add(l);
      if (coolants.size >= 2) {
        // 配置面板是游戏 UI 的一部分，出问题也不能把面板带崩（和 display 一样兜住）
        ComboUi.safe("combineditemturret:coolantSelect", () -> {
          if (present.size >= 2)
            table.row();
          ItemSelection.buildTable(CombinedItemTurret.this, table, coolants,
              () -> selectedCoolant, l -> configure(l));
        });
      }
    }

    @Override
    public Object config() {
      return selected;
    }

    // 地图区里只写"原版物品炮台那一份字节"（super.write = ItemTurretBuild 的弹仓格式），
    // 模组自己的字段（选中的弹药 + 精确弹量）挪到自定义存档块 ComboSaveState —— 详见 ComboSaved。
    @Override
    public byte version() {
      return combine.saves.ComboSaveState.vanillaVersion(block);
    }

    @Override
    public void write(Writes write) {
      super.write(write);
    }

    // ==================== 联机快照（block snapshot）：弹仓发精确值 ====================
    //
    // 【用户报】"客户端视角内炮台弹药时常归零然后恢复"。
    //
    // 联机同步走的是原版 block snapshot：服务端 `build.writeSync()` → 客户端
    // `tile.build.readSync()`（NetClient.blockSnapshot），而 writeSync = writeBase + write()，
    // 也就是说弹仓用的还是**原版 ItemTurretBuild 的字节**：
    //
    //   write(): `write.b(ammo.size); write.s(item.id); write.s(entry.amount);`
    //   read():  `int itemAmount = Math.min(read.s(), maxAmmo);`
    //
    // 这两句都是给**单台**炮塔写的，组合体的弹仓不是这个口径：
    //   · 数量写成 **short**：整组囤到 32768 以上就溢出成负数 → 客户端 `totalAmmo` 变负
    //     → 弹药条直接显示 0（等打掉几发/下一份快照又跳回去 = "归零然后恢复"）；
    //   · 读的时候还按**单台** maxAmmo 夹：3 台 duo（单台 30）囤到 90，客户端只读出 30
    //     —— 客户端看到的弹药永远只有一小截（实测 90 → 30；40000 → -25536）。
    //
    // 组合体的弹仓上限是整组的（perItemCap = Σ 各台 maxAmmo，见 pullAmmoFromPool 注释），
    // 所以快照里必须由模组自己追加一段**精确弹仓**（int 数量、不夹单台上限），
    // 客户端读完覆盖掉原版那一段。存档路径不受影响：那是 ComboSaveState 的
    // writeCombo/readCombo（本来就是精确的 int）。
    //
    // 注意：writeSync/readSync 只被联机快照调用（NetServer.writeBlockSnapshots /
    // requestBlockSnapshot → NetClient.blockSnapshot），地图存档走 writeAll/readAll，
    // 所以这里追加字节不会影响"关掉模组后存档还能读"。

    /** 这条弹药条目要不要进快照（和 writeCombo 同一套过滤）。 */
    private boolean syncableAmmo(Turret.AmmoEntry e) {
      return e instanceof ItemTurret.ItemEntry ie && ie.item != null && e.type() != null;
    }

    @Override
    public void writeSync(Writes write) {
      super.writeSync(write);
      write.s(selected == null ? -1 : selected.id);
      int count = 0;
      for (Turret.AmmoEntry e : ammo)
        if (syncableAmmo(e))
          count++;
      write.i(count);
      for (Turret.AmmoEntry e : ammo) {
        if (!syncableAmmo(e))
          continue;
        write.s(((ItemTurret.ItemEntry) e).item.id);
        write.i(e.amount);
      }
    }

    /**
     * 读服务端快照：先按原版字节读（万一对端是没这段的老版本，弹仓至少不是空的），
     * 再用模组自己的精确弹仓覆盖。
     */
    @Override
    public void readSync(Reads read, byte revision) {
      super.readSync(read, revision);
      try {
        short sel = read.s();
        int count = read.i();
        if (count < 0 || count > 4096)
          return; // 对端数据不对：保留原版那份，别把这一包后面的方块读歪
        ammo.clear();
        totalAmmo = 0;
        for (int i = 0; i < count; i++) {
          Item item = content.item(read.s());
          int amount = read.i();
          if (item == null || amount <= 0)
            continue;
          ItemTurret owner = ownerFor(item);
          ammo.add(AmmoEntries.create(owner == null ? (ItemTurret) block : owner, item, amount));
          totalAmmo += amount;
        }
        selected = sel == -1 ? null : content.item(sel);
        if (selected != null && !acceptsAmmo(selected))
          selected = null;
        comboDirty = true;
      } catch (Throwable t) {
        // 快照读崩会把整包里后面的建筑读歪（NetClient.blockSnapshot 是个循环），必须吞掉
        arc.util.Log.err("[combine] 读组合炮塔联机快照失败（弹仓按原版字节显示）", t);
      }
    }

    @Override
    public void writeCombo(Writes write) {
      write.s(selected == null ? -1 : selected.id);
      write.i(ammo.size);
      for (Turret.AmmoEntry e : ammo) {
        if (e == null || ((ItemTurret.ItemEntry) e).item == null || e.type() == null)
          continue;
        Item item = ((ItemTurret.ItemEntry) e).item;
        write.i(item.id);
        write.i(e.amount);
      }
    }

    @Override
    public void read(Reads read, byte revision) {
      super.read(read, revision);
      // 旧档（≤2.6）：模组字段直接续写在地图区里
      if (revision >= 10) {
        readCombo(read, revision);
        return;
      }
      comboDirty = true;
    }

    @Override
    public void readCombo(Reads read, byte revision) {
      short id = read.s();
      selected = id == -1 ? null : content.item(id);
      int entries = read.i();
      ammo.clear();
      totalAmmo = 0;
      for (int i = 0; i < entries; i++) {
        Item item = content.item(read.i());
        int amount = read.i();
        if (item == null || amount <= 0)
          continue;
        ammo.add(AmmoEntries.create((ItemTurret) block, item, amount));
        totalAmmo += amount;
      }
      if (selected != null && !acceptsAmmo(selected))
        selected = null;
      if (selected == null) {
        for (Turret.AmmoEntry e : ammo) {
          if (e == null || ((ItemTurret.ItemEntry) e).item == null || e.amount <= 0)
            continue;
          Item it = ((ItemTurret.ItemEntry) e).item;
          if (acceptsAmmo(it)) {
            selected = it;
            break;
          }
        }
      }
      comboDirty = true;
    }

    @Override
    public void display(Table table) {
      if (!ComboUi.detail()) { super.display(table); return; }
      // 面板每帧都会被调用：绝不能让异常抛回游戏（否则整个游戏崩，且面板只画一半）
      ComboUi.safe("combineditemturret:display", () -> displayInner(table));
    }

    void displayInner(Table table) {
      table.table(cont -> {
        cont.top().left();
        cont.defaults().growX().left();
        cont.table(t -> {
          t.left();
          TextureRegion icon = block.getDisplayIcon(tile);
          if (icon == null)
            icon = Core.atlas.find("clear");
          t.add(new Image(icon)).size(8 * 4);
          int count = ComboNet.displayMembers(this, group().size).size;
          String title = count > 1 ? "[accent]组合物品炮塔[] x" + count + "\n" + block.getDisplayName(tile)
              : block.getDisplayName(tile);
          t.labelWrap(title).left().width(160f).padLeft(4);
        }).growX().left();
        cont.row();
        if (team != mindustry.Vars.player.team())
          return;

        // 只留过程量条（血量）：弹药/物品/液体/电力这些条都挪到悬浮面板（用户要求
        // display() 里别再列物品/液体/电力）。
        cont.table(bars -> {
          bars.defaults().growX().height(18f).pad(4);
          if (!arc.math.Mathf.zero(block.health, 0.001f)) {
            final float h = health, mh = maxHealth;
            bars.add(new Bar(
                () -> Core.bundle.get("stat.health", "Health") + " " + (int) Math.max(h, 0),
                () -> Pal.health,
                () -> arc.math.Mathf.clamp(h / mh)));
            bars.row();
          }
        }).growX();
        cont.row();

        Table comboIO = new Table();
        comboIO.left();
        comboIO.update(() -> {
          comboIO.clearChildren();
          buildComboIO(comboIO);
        });
        cont.add(comboIO).growX().left();
      }).width(260f).left();
    }

    public void buildComboIO(Table table) {
      table.left();
      ComboUi.addComposition(table, this, group().size);
    }
  }
}
