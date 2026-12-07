package combine.defense;
import combine.net.ComboNet;
import combine.util.ComboReflect;
import combine.util.ComboUi;
import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.Blending;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.graphics.g2d.TextureRegion;
import arc.func.Cons;
import arc.math.Mathf;
import arc.math.geom.Intersector;
import arc.scene.ui.Image;
import arc.scene.ui.layout.Table;
import arc.struct.IntSet;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectSet;
import arc.struct.Queue;
import arc.struct.Seq;
import arc.util.Strings;
import arc.util.Time;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.content.Fx;
import mindustry.game.EventType.Trigger;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Bullet;
import mindustry.gen.Groups;
import mindustry.graphics.Drawf;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.logic.LAccess;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.ui.Bar;
import mindustry.ui.ReqImage;
import mindustry.world.Block;
import mindustry.world.consumers.Consume;
import mindustry.world.consumers.ConsumeItems;
import mindustry.world.consumers.ConsumeLiquid;
import mindustry.world.consumers.ConsumeLiquids;
import mindustry.world.consumers.ConsumePower;
import mindustry.world.meta.Stat;
import mindustry.world.meta.StatUnit;
import mindustry.world.modules.ItemModule;
import mindustry.world.modules.LiquidModule;

import static mindustry.Vars.*;
import static mindustry.Vars.iconMed;

import mindustry.world.blocks.defense.ForceProjector;

public class CombinedForceProjector extends ForceProjector {
    public boolean allowCrossTypeCombo = false;
    public float baseLiquidCapacity = 10f;
    public float displayLiquid;

    public Seq<Item> cachedItems = new Seq<>();
    public Seq<Liquid> cachedLiquids = new Seq<>();

    // 自己的 shieldConsumer，访问共享状态
    protected static CombinedForceProjector paramBlock;
    protected static CombinedForceProjectorBuild paramEntity;
  protected static final Cons<Bullet> comboShieldConsumer = bullet -> {
        if (bullet.team != paramEntity.team && bullet.type.absorbable && !bullet.absorbed &&
                Intersector.isInRegularPolygon(paramBlock.sides, paramEntity.x, paramEntity.y, paramEntity.realRadius(),
                        paramBlock.shieldRotation, bullet.x, bullet.y)) {
            bullet.absorb();
            paramBlock.hitSound.at(bullet.x, bullet.y, 1f + Mathf.range(0.1f), paramBlock.hitSoundVolume);
            paramBlock.absorbEffect.at(bullet);
            paramEntity.hit = 1f;
            paramEntity.setBuildup(paramEntity.getBuildup() + bullet.type.shieldDamage(bullet));
        }
    };

  public CombinedForceProjector(String name) {
    super(name);
    buildType = () -> new CombinedForceProjectorBuild();
    conductivePower = true;
    hasItems = true;
    hasLiquids = true;
    sync = true;
  }

  @Override
  public void init() {
        super.init();
        if (ComboReflect.captureBaseLiquidCapOnce(this)) {
            baseLiquidCapacity = liquidCapacity;
            displayLiquid = liquidCapacity;
        }
        liquidCapacity = 9999f;
        if (!hasLiquids)
            displayLiquid = 0;
        hasLiquids = true;
        hasItems = true;

        cachedItems.clear();
        conductivePower = true;
        cachedLiquids.clear();
        if (consumers != null) {
            for (Consume cons : consumers) {
                if (cons instanceof ConsumeItems ci) {
                    for (var stack : ci.items) {
                        if (!cachedItems.contains(stack.item))
                            cachedItems.add(stack.item);
                    }
                } else if (cons instanceof ConsumeLiquid cl) {
                    if (!cachedLiquids.contains(cl.liquid))
                        cachedLiquids.add(cl.liquid);
                } else if (cons instanceof ConsumeLiquids cls) {
                    for (var stack : cls.liquids) {
                        if (!cachedLiquids.contains(stack.liquid))
                            cachedLiquids.add(stack.liquid);
                    }
                }
            }
        }

        // 禁用环境音循环：避免触发 SoundControl 环境音线程在 Android 上的
        // IllegalThreadStateException（Thread.start 崩溃）
        ambientSound = mindustry.gen.Sounds.none;
        ambientSoundVolume = 0f;
    }

    @Override
    public void setStats() {
        super.setStats();
        stats.remove(Stat.liquidCapacity);
        stats.add(Stat.liquidCapacity, displayLiquid, StatUnit.liquidUnits);
    }

    public class CombinedForceProjectorBuild extends ForceBuild implements combine.saves.ComboSaved {
        public CombinedForceProjectorBuild comboLeader;
        public Seq<CombinedForceProjectorBuild> comboGroup = new Seq<>();
        public boolean comboDirty = true;
        public float comboTotalLiquidCap = 0f;
        public int comboTotalItemCap = 0;
        public int pendingLeaderPos = -1;

        // 组合体共享护盾核心状态（只有 leader 持有）
        public float comboBuildup = 0f;
        public boolean comboBroken = true;

        public CombinedForceProjectorBuild leader() {
            if (comboLeader != null && (!comboLeader.isValid() || comboLeader.tile == null)) {
                comboLeader = null;
                comboDirty = true; // FIX: 失联后允许重建组合
            }
            return comboLeader == null ? this : comboLeader;
        }

        public boolean isLeader() {
            return leader() == this;
        }

        public Seq<CombinedForceProjectorBuild> group() {
            CombinedForceProjectorBuild l = leader();
            if (l.comboGroup == null)
                l.comboGroup = new Seq<>();
            return l.comboGroup;
        }

        // 获取/设置共享 buildup / broken
        public float getBuildup() {
            return isLeader() ? comboBuildup : leader().comboBuildup;
        }

        public void setBuildup(float v) {
            if (isLeader())
                comboBuildup = v;
            else
                leader().comboBuildup = v;
        }

        public boolean getBroken() {
            return isLeader() ? comboBroken : leader().comboBroken;
        }

        public void setBroken(boolean v) {
            if (isLeader())
                comboBroken = v;
            else
                leader().comboBroken = v;
        }

        // 同步共享状态到本地字段（供原版方法使用）
        public void syncToLocal() {
            this.buildup = getBuildup();
            this.broken = getBroken();
        }

        // ===== 组合体总盾容 =====
        public float getComboMaxShield() {
            float total = 0f;
            for (CombinedForceProjectorBuild member : group()) {
                if (!member.isValid())
                    continue;
                CombinedForceProjector b = (CombinedForceProjector) member.block;
                total += b.shieldHealth + b.phaseShieldBoost * member.phaseHeat;
            }
            return total;
        }

        // ===== 组合体总修复速度（所有成员贡献）=====
        public float getComboCooldown() {
            float total = 0f;
            for (CombinedForceProjectorBuild member : group()) {
                if (!member.isValid())
                    continue;
                CombinedForceProjector b = (CombinedForceProjector) member.block;
                float scale = !getBroken() ? b.cooldownNormal : b.cooldownBrokenBase;
                if (b.coolantConsumer != null && b.coolantConsumer.efficiency(member) > 0) {
                    b.coolantConsumer.update(member);
                    scale *= (b.cooldownLiquid * (1f + (member.liquids.current().heatCapacity - 0.4f) * 0.9f));
                }
                total += scale;
            }
            return total;
        }

        // ===== 标准组合体逻辑 =====
        public void rebuildCombo() {
            Seq<CombinedForceProjectorBuild> oldGroup = comboGroup != null ? new Seq<>(comboGroup) : new Seq<>();
            comboGroup = new Seq<>();
            comboGroup.add(this);
            // 分组 BFS 穿过组合节点/连接器：被节点连上 = 效果相当于直接组合（同 LinkWall 语义）
            for (Building b : ComboReflect.linkedReachable(this,
                    o -> o instanceof CombinedForceProjectorBuild other && other.team == team && other.isValid(),
                    (cur, o) -> true)) {
                if (b != this)
                    comboGroup.add((CombinedForceProjectorBuild) b);
            }
            CombinedForceProjectorBuild newLeader = this;
            for (CombinedForceProjectorBuild b : comboGroup)
                if (b.isValid() && b.pos() < newLeader.pos())
                    newLeader = b;
            Seq<CombinedForceProjectorBuild> newGroup = new Seq<>(comboGroup);
            newLeader.comboGroup = newGroup;

            // 护盾核心状态继承：重建【前】收拢所有旧 leader（本组 + 被合并组）
            float carriedBuildup = 0f;
            boolean carriedBroken = false;
            for (CombinedForceProjectorBuild b : comboGroup) {
                if (b.isValid() && b.comboLeader == null) {
                    carriedBuildup += b.comboBuildup;
                    b.comboBuildup = 0f;
                    if (b.comboBroken)
                        carriedBroken = true;
                }
            }

            for (CombinedForceProjectorBuild b : newGroup) {
                if (b.isValid()) {
                    b.comboLeader = newLeader;
                    b.comboGroup = newGroup;
                    b.comboDirty = false;
                }
            }
            newLeader.comboLeader = null;
            float totalLiqCap = 0f;
            int totalItemCap = 0;
            for (CombinedForceProjectorBuild b : newGroup) {
                if (b.isValid()) {
                    totalLiqCap += ((CombinedForceProjector) b.block).baseLiquidCapacity;
                    totalItemCap += b.block.itemCapacity;
                }
            }
            for (CombinedForceProjectorBuild b : newGroup) {
                if (b.isValid()) {
                    // 【不共享液体】每台只算自己的液容量（和物品同一口径）
                    b.comboTotalLiquidCap = combine.net.ComboShare.shares(newLeader, combine.net.ComboShare.LIQUIDS)
                            ? totalLiqCap : Math.max(ComboReflect.baseLiquidCap(b), 1f);
                    // 【不共享物品】面板上"物品"没勾 = 每台各留各的模块，容量也只算自己那份
                    b.comboTotalItemCap = combine.net.ComboShare.shares(newLeader, combine.net.ComboShare.ITEMS)
                            ? totalItemCap : Math.max(ComboReflect.baseItemCap(b), 1);
                }
            }
            if (oldGroup.size > newGroup.size)
                splitAssets(oldGroup, newGroup);
            shareModules(newLeader);
            newLeader.comboBuildup = carriedBuildup;
            newLeader.comboBroken = carriedBroken;
            // 新成员加入组合体时，所有力墙立刻展开
            if (oldGroup.size > 0 && newGroup.size > oldGroup.size) {
                newLeader.comboBroken = false;
            }
            for (CombinedForceProjectorBuild old : oldGroup) {
                if (old != this && old.isValid() && !newGroup.contains(old)) {
                    old.comboLeader = null;
                    old.comboGroup = new Seq<>();
                    old.comboDirty = true;
                    old.comboTotalLiquidCap = 0f;
                    old.comboTotalItemCap = 0;
                }
            }
        }

        public void splitAssets(Seq<CombinedForceProjectorBuild> oldGroup, Seq<CombinedForceProjectorBuild> newGroup) {
            // FIX[双重拆分]: 网络层(ComboNet)可能已把池子按组件拆过一轮、给部分成员发过新模块。
            // 那些份额先并回主池（新组长持有的模块），再由本地逻辑按容量统一重分，
            // 否则两轮拆分各分各的，总额对不上账（物资凭空丢/复制）。
            CombinedForceProjectorBuild newLeader = null;
            for (CombinedForceProjectorBuild b : newGroup)
                if (b.isValid() && (newLeader == null || b.pos() < newLeader.pos()))
                    newLeader = b;
            if (newLeader == null)
                newLeader = this;
            ItemModule poolItems = newLeader.items;
            LiquidModule poolLiquids = newLeader.liquids;
            // 【池子可能不只本组在用】核心库存 / 组合节点接过来的别的组合体也在引用它时，
            // 本地拆分一律不动这口池子（退出成员拿空模块，由 ComboNet 按网络重新分配）。
            // 否则就是从核心库存里搬东西给退出的工厂 —— 用户报的"拆工厂时核心里的东西全没了"。
            // 【不共享物品】没有"公共池"：谁也别并进来、退出成员也别被换成空模块（否则等于丢物品）
            boolean localShareItems = combine.net.ComboShare.shares(newLeader, combine.net.ComboShare.ITEMS);
            boolean poolOurs = localShareItems && !ComboReflect.itemPoolSharedOutside(poolItems, oldGroup);
            // 【不共享液体】没有"公共液池"：退出成员各留各的（否则会被换成空模块 = 丢液体）
            boolean localShareLiquids = combine.net.ComboShare.shares(newLeader, combine.net.ComboShare.LIQUIDS);
            boolean liquidPoolOurs = localShareLiquids && !ComboReflect.liquidPoolSharedOutside(poolLiquids, oldGroup);
            for (CombinedForceProjectorBuild b : oldGroup) {
                if (!b.isValid()) continue;
                if (poolOurs && poolItems != null && b.items != null && b.items != poolItems) {
                    for (Item item : content.items()) {
                        int amt = b.items.get(item);
                        if (amt > 0) { poolItems.add(item, amt); b.items.remove(item, amt); }
                    }
                }
                if (liquidPoolOurs && poolLiquids != null && b.liquids != null && b.liquids != poolLiquids) {
                    for (Liquid liquid : content.liquids()) {
                        float amt = b.liquids.get(liquid);
                        if (amt > 0.001f) { poolLiquids.add(liquid, amt); b.liquids.remove(liquid, amt); }
                    }
                }
            }
            CombinedForceProjectorBuild oldLeader = newLeader;
            ItemModule oldItems = poolItems;
            LiquidModule oldLiquids = poolLiquids;
            Seq<CombinedForceProjectorBuild> kicked = new Seq<>();
            for (CombinedForceProjectorBuild b : oldGroup)
                if (b.isValid() && !newGroup.contains(b))
                    kicked.add(b);
            int oldTotalItemCap = 0;
            float oldTotalLiquidCap = 0f;
            for (CombinedForceProjectorBuild b : oldGroup) {
                if (b.isValid()) {
                    oldTotalItemCap += b.block.itemCapacity;
                    oldTotalLiquidCap += ((CombinedForceProjector) b.block).baseLiquidCapacity;
                }
            }
            int[] itemCaps = new int[kicked.size];
            float[] liquidCaps = new float[kicked.size];
            int kickedTotalItemCap = 0;
            float kickedTotalLiquidCap = 0f;
            for (int i = 0; i < kicked.size; i++) {
                CombinedForceProjectorBuild b = kicked.get(i);
                itemCaps[i] = b.block.itemCapacity;
                liquidCaps[i] = ((CombinedForceProjector) b.block).baseLiquidCapacity;
                kickedTotalItemCap += itemCaps[i];
                kickedTotalLiquidCap += liquidCaps[i];
            }
            ItemModule[] newItemMods = new ItemModule[kicked.size];
            LiquidModule[] newLiquidMods = new LiquidModule[kicked.size];
            for (int i = 0; i < kicked.size; i++) {
                newItemMods[i] = new ItemModule();
                newLiquidMods[i] = new LiquidModule();
            }
            if (poolOurs && oldItems != null && oldTotalItemCap > 0 && kickedTotalItemCap > 0) {
                int[] kickedAllocated = new int[kicked.size];
                for (Item item : cachedItems) {
                    int total = oldItems.get(item);
                    if (total <= 0)
                        continue;
                    int kickedTotalShare = Math.round(total * (float) kickedTotalItemCap / oldTotalItemCap);
                    kickedTotalShare = Math.min(kickedTotalShare, total);
                    int remaining = kickedTotalShare;
                    for (int i = 0; i < kicked.size; i++) {
                        int ideal = (i == kicked.size - 1) ? remaining
                                : Math.round(kickedTotalShare * (float) itemCaps[i] / kickedTotalItemCap);
                        ideal = Math.min(ideal, remaining);
                        int canTake = Math.max(0, itemCaps[i] - kickedAllocated[i]);
                        int share = ideal; // 不做容量硬截断：超出份额暂时超容保留，宁可超容也不丢物品
                        if (share > 0) {
                            newItemMods[i].add(item, share);
                            kickedAllocated[i] += share;
                            remaining -= share;
                        }
                    }
                    oldItems.remove(item, kickedTotalShare - remaining);
                }
            }
            if (liquidPoolOurs && oldLiquids != null && oldTotalLiquidCap > 0.001f && kickedTotalLiquidCap > 0.001f) {
                float[] kickedAllocated = new float[kicked.size];
                for (Liquid liquid : cachedLiquids) {
                    float total = oldLiquids.get(liquid);
                    if (total <= 0.001f)
                        continue;
                    float kickedTotalShare = total * kickedTotalLiquidCap / oldTotalLiquidCap;
                    kickedTotalShare = Math.min(kickedTotalShare, total);
                    float remaining = kickedTotalShare;
                    for (int i = 0; i < kicked.size; i++) {
                        float ideal = (i == kicked.size - 1) ? remaining
                                : kickedTotalShare * liquidCaps[i] / kickedTotalLiquidCap;
                        ideal = Math.min(ideal, remaining);
                        float canTake = Math.max(0f, liquidCaps[i] - kickedAllocated[i]);
                        float share = ideal; // 不做容量硬截断：超出份额暂时超容保留，宁可超容也不丢物品
                        if (share > 0.001f) {
                            newLiquidMods[i].add(liquid, share);
                            kickedAllocated[i] += share;
                            remaining -= share;
                        }
                    }
                    oldLiquids.remove(liquid, kickedTotalShare - remaining);
                }
            }
            if (poolOurs && oldItems != null)
                for (CombinedForceProjectorBuild b : newGroup)
                    if (b.isValid())
                        b.items = oldItems;
            if (liquidPoolOurs && oldLiquids != null)
                for (CombinedForceProjectorBuild b : newGroup)
                    if (b.isValid())
                        b.liquids = oldLiquids;
            for (int i = 0; i < kicked.size; i++) {
                CombinedForceProjectorBuild b = kicked.get(i);
                if (poolOurs) b.items = newItemMods[i];
                if (liquidPoolOurs) b.liquids = newLiquidMods[i];
            }
        }

        public void shareModules(CombinedForceProjectorBuild leader) {
            int totalItemCap = leader.comboTotalItemCap;
            float totalLiquidCap = leader.comboTotalLiquidCap;
            if (leader.items == null) {
                for (CombinedForceProjectorBuild m : group())
                    if (m.items != null) {
                        leader.items = m.items;
                        break;
                    }
            }
            if (leader.liquids == null) {
                for (CombinedForceProjectorBuild m : group())
                    if (m.liquids != null) {
                        leader.liquids = m.liquids;
                        break;
                    }
            }
            // 【池子归属】组里有人拿着"组外也在用"的那份模块（核心库存/网络池）时，
            // 组长必须换成那一份再并池：否则会把核心库存复制进组长自己的模块里
            //（核心没动、工厂也多一份同样的物品），网络层随后把这多出来的一份并回核心 —— 库存凭空翻倍。
            ObjectSet<ItemModule> sharedItemPools = ComboReflect.itemPoolsSharedOutside(group());
            ObjectSet<LiquidModule> sharedLiquidPools = ComboReflect.liquidPoolsSharedOutside(group());
            ItemModule sharedItems = sharedItemPools.isEmpty() ? null : sharedItemPools.first();
            // 【不共享物品】没勾"物品"时谁也别并谁（拆开由 ComboNet 按单台粒度做，见 perMemberGroups）
            boolean localShareItems = combine.net.ComboShare.shares(leader, combine.net.ComboShare.ITEMS);
            if (localShareItems && sharedItems != null) leader.items = sharedItems;
            LiquidModule sharedLiquids = sharedLiquidPools.isEmpty() ? null : sharedLiquidPools.first();
            boolean localShareLiquids = combine.net.ComboShare.shares(leader, combine.net.ComboShare.LIQUIDS);
            if (localShareLiquids && sharedLiquids != null) leader.liquids = sharedLiquids;
            ObjectSet<ItemModule> processedItems = new ObjectSet<>();
            ObjectSet<LiquidModule> processedLiquids = new ObjectSet<>();
            if (localShareItems && leader.items != null) {
                processedItems.add(leader.items);
                for (CombinedForceProjectorBuild m : group()) {
                    if (m != leader && m.isValid() && m.items != null && !processedItems.contains(m.items)
                            // 组外也在用的模块不能"全额并入"（并入不清空源模块 = 凭空多一份）
                            && !sharedItemPools.contains(m.items)) {
                        processedItems.add(m.items);
                        for (Item item : content.items()) {
                            int amt = m.items.get(item);
                            if (amt > 0) {
                                int canAccept = Math.max(0, totalItemCap - leader.items.total());
                                int transfer = amt; // 全额并入：总量必然 ≤ 合并后容量，截断只会丢物品
                                if (transfer > 0)
                                    leader.items.add(item, transfer);
                            }
                        }
                    }
                }
                for (CombinedForceProjectorBuild m : group())
                    if (m.isValid())
                        m.items = leader.items;
                if (leader.items != null) leader.items.stopFlow(); // 组内搬池子不算流量（见 ComboNet.moveItems）
            }
            if (localShareLiquids && leader.liquids != null) {
                processedLiquids.add(leader.liquids);
                for (CombinedForceProjectorBuild m : group()) {
                    if (m != leader && m.isValid() && m.liquids != null && !processedLiquids.contains(m.liquids)
                            && !sharedLiquidPools.contains(m.liquids)) {
                        processedLiquids.add(m.liquids);
                        for (Liquid liquid : content.liquids()) {
                            float amt = m.liquids.get(liquid);
                            if (amt > 0.001f) {
                                float canAccept = Math.max(0f, totalLiquidCap - leader.liquids.get(liquid));
                                float transfer = amt; // 全额并入：总量必然 ≤ 合并后容量，截断只会丢物品
                                if (transfer > 0.001f)
                                    leader.liquids.add(liquid, transfer);
                            }
                        }
                    }
                }
                for (CombinedForceProjectorBuild m : group())
                    if (m.isValid())
                        m.liquids = leader.liquids;
                if (leader.liquids != null) leader.liquids.stopFlow(); // 组内搬池子不算流量（见 ComboNet.moveItems）
            }
        }

        @Override
        public void placed() {
            super.placed();
            comboDirty = true;
            for (Building b : proximity) {
                if (b instanceof CombinedForceProjectorBuild o && o.team == team && o.isValid()) {
                    o.comboDirty = true;
                    CombinedForceProjectorBuild l = o.leader();
                    if (l != null)
                        l.comboDirty = true;
                }
            }
        }

        @Override
        public void created() {
            super.created();
            comboDirty = true;
        }

        @Override
        public void onProximityUpdate() {
            super.onProximityUpdate();
            comboDirty = true;
            for (CombinedForceProjectorBuild m : group())
                if (m.isValid())
                    m.comboDirty = true;
        }

        @Override
        public void onRemoved() {
            Seq<CombinedForceProjectorBuild> members = new Seq<>(group());
            boolean wasLeader = isLeader();
            ItemModule oldItems = this.items;
            LiquidModule oldLiquids = this.liquids;
            // 【别动不属于本组的池子】核心库存/别的组合体也在用的那份模块：既不能按容量
            // "分一份给幸存者"（那是从核心库存里搬东西），也不能复制一份（核心库存会凭空翻倍）。
            boolean poolOurs = !ComboReflect.itemPoolSharedOutside(oldItems, members);
            boolean liquidPoolOurs = !ComboReflect.liquidPoolSharedOutside(oldLiquids, members);
            if (!wasLeader) {
                if (items != null) {
                    boolean shared = false;
                    for (CombinedForceProjectorBuild m : members)
                        if (m != this && m.isValid() && m.items == this.items) {
                            shared = true;
                            break;
                        }
                    if (shared)
                        items = new ItemModule();
                }
                if (liquids != null) {
                    boolean shared = false;
                    for (CombinedForceProjectorBuild m : members)
                        if (m != this && m.isValid() && m.liquids == this.liquids) {
                            shared = true;
                            break;
                        }
                    if (shared)
                        liquids = new LiquidModule();
                }
            }
            if (wasLeader) {
                Seq<CombinedForceProjectorBuild> survivors = new Seq<>();
                for (CombinedForceProjectorBuild b : members)
                    if (b != this && b.isValid())
                        survivors.add(b);
                int[] itemCaps = new int[survivors.size];
                float[] liquidCaps = new float[survivors.size];
                int totalItemCap = 0;
                float totalLiquidCap = 0f;
                for (int i = 0; i < survivors.size; i++) {
                    CombinedForceProjectorBuild b = survivors.get(i);
                    itemCaps[i] = b.block.itemCapacity;
                    liquidCaps[i] = ((CombinedForceProjector) b.block).baseLiquidCapacity;
                    totalItemCap += itemCaps[i];
                    totalLiquidCap += liquidCaps[i];
                }
                ItemModule[] itemMods = new ItemModule[survivors.size];
                LiquidModule[] liquidMods = new LiquidModule[survivors.size];
                for (int i = 0; i < survivors.size; i++) {
                    itemMods[i] = new ItemModule();
                    liquidMods[i] = new LiquidModule();
                }
                if (poolOurs && oldItems != null && totalItemCap > 0) {
                    int[] allocated = new int[survivors.size];
                    for (Item item : cachedItems) {
                        int total = oldItems.get(item);
                        if (total <= 0)
                            continue;
                        int remaining = total;
                        for (int i = 0; i < survivors.size; i++) {
                            int ideal = (i == survivors.size - 1) ? remaining
                                    : Math.round(total * (float) itemCaps[i] / totalItemCap);
                            ideal = Math.min(ideal, remaining);
                            int canTake = Math.max(0, itemCaps[i] - allocated[i]);
                            int share = ideal; // 不做容量硬截断：超出份额暂时超容保留，宁可超容也不丢物品
                            if (share > 0) {
                                itemMods[i].add(item, share);
                                allocated[i] += share;
                                remaining -= share;
                            }
                        }
                    }
                }
                if (liquidPoolOurs && oldLiquids != null && totalLiquidCap > 0.001f) {
                    float[] allocated = new float[survivors.size];
                    for (Liquid liquid : cachedLiquids) {
                        float total = oldLiquids.get(liquid);
                        if (total <= 0.001f)
                            continue;
                        float remaining = total;
                        for (int i = 0; i < survivors.size; i++) {
                            float ideal = (i == survivors.size - 1) ? remaining
                                    : total * liquidCaps[i] / totalLiquidCap;
                            ideal = Math.min(ideal, remaining);
                            float canTake = Math.max(0f, liquidCaps[i] - allocated[i]);
                            float share = ideal; // 不做容量硬截断：超出份额暂时超容保留，宁可超容也不丢物品
                            if (share > 0.001f) {
                                liquidMods[i].add(liquid, share);
                                allocated[i] += share;
                                remaining -= share;
                            }
                        }
                    }
                }
                // 共享护盾 buildup/broken 分配给幸存者（原实现随 leader 一起销毁）
                for (int i = 0; i < survivors.size; i++) {
                    CombinedForceProjectorBuild b = survivors.get(i);
                    b.comboBuildup = survivors.size == 1 ? comboBuildup : comboBuildup / survivors.size;
                    b.comboBroken = comboBroken;
                }

                for (int i = 0; i < survivors.size; i++) {
                    CombinedForceProjectorBuild b = survivors.get(i);
                    b.items = itemMods[i];
                    b.liquids = liquidMods[i];
                    b.comboLeader = null;
                    b.comboGroup = new Seq<>();
                    b.comboDirty = true;
                    b.comboTotalLiquidCap = 0f;
                    b.comboTotalItemCap = 0;
                }
            } else {
                CombinedForceProjectorBuild leader = leader();
                if (leader != null && leader.isValid() && leader != this)
                    leader.comboDirty = true;
            }
            comboLeader = null;
            comboGroup = new Seq<>();
            comboDirty = false;
            comboTotalLiquidCap = 0f;
            comboTotalItemCap = 0;
            super.onRemoved();
        }

        // ===== 覆盖核心 updateTile：共享盾容 + 共享修复，各自独立绘制/范围 =====
        @Override
        public void updateTile() {
          // 关掉相邻自动组合（总开关 / 只保留超级组合）/ 不是玩家队伍：照常跑自己的逻辑 ——
          // 分组被 ComboTeams.playerTeam 挡成"只有自己"时 = 原版单机行为（见 ComboReflect.markSolo）。
          if (!combine.util.ComboTeams.playerTeam(team)) combine.util.ComboReflect.markSolo(this);
            if (pendingLeaderPos != -1) {
                Building b = world.build(pendingLeaderPos);
                if (b instanceof CombinedForceProjectorBuild leaderBuild && leaderBuild.isValid()
                        && leaderBuild.team == team) {
                    comboLeader = leaderBuild;
                    if (leaderBuild.items != null)
                        items = leaderBuild.items;
                    if (leaderBuild.liquids != null)
                        liquids = leaderBuild.liquids;
                } else {
                    comboLeader = null;
                }
                pendingLeaderPos = -1;
                comboDirty = true;
            }
            if (isLeader() && comboDirty)
                rebuildCombo();
            if (liquids != null && comboTotalLiquidCap > 0.001f) {
                for (Liquid l : content.liquids()) {
                    float amt = liquids.get(l);
                    if (amt > comboTotalLiquidCap + 0.001f) {
                        liquids.remove(l, amt - comboTotalLiquidCap);
                    }
                }
            }

            // 同步共享 buildup/broken 到本地字段
            syncToLocal();

            CombinedForceProjector block = (CombinedForceProjector) this.block;

            // phaseHeat 独立更新
            boolean phaseValid = itemConsumer != null && itemConsumer.efficiency(this) > 0;
            phaseHeat = Mathf.lerpDelta(phaseHeat, Mathf.num(phaseValid), 0.1f);
            if (phaseValid && !broken && timer(timerUse, block.phaseUseTime / timeScale) && efficiency > 0) {
                consume();
            }

            // warmup / radscl 独立更新
            warmup = Mathf.lerpDelta(warmup, efficiency, 0.1f);
            radscl = Mathf.lerpDelta(radscl, broken ? 0f : warmup, 0.05f);

            if (Mathf.chanceDelta(buildup / block.shieldHealth * 0.1f)) {
                Fx.reactorsmoke.at(x + Mathf.range(tilesize / 2f), y + Mathf.range(tilesize / 2f));
            }

            // 只有 leader 负责修复共享 buildup
            if (isLeader() && comboBuildup > 0) {
                float comboCooldown = getComboCooldown();
                comboBuildup = Math.max(0f, comboBuildup - delta() * comboCooldown);
            }
            if (isLeader()) {
                if (comboBroken && comboBuildup <= 0) {
                    comboBroken = false;
                }
                float maxShield = getComboMaxShield();
                if (comboBuildup >= maxShield && !comboBroken) {
                    comboBroken = true;
                    comboBuildup = maxShield;
                    block.shieldBreakEffect.at(x, y, realRadius(), team.color, block);
                    block.breakSound.at(x, y);
                    if (team != state.rules.defaultTeam) {
                        Events.fire(Trigger.forceProjectorBreak);
                    }
                }
            }

            if (hit > 0f) {
                hit -= 1f / 5f * Time.delta;
            }

            // 每个成员独立执行子弹偏转
            deflectBullets();
        }

        // ===== 自己的 deflectBullets，使用共享状态 =====
        @Override
        public void deflectBullets() {
            float realRadius = realRadius();
            if (realRadius > 0 && !broken) {
                paramBlock = (CombinedForceProjector) this.block;
                paramEntity = this;
                Groups.bullet.intersect(x - realRadius, y - realRadius, realRadius * 2f, realRadius * 2f,
                        comboShieldConsumer);
            }
        }

        // ===== 保持原版 realRadius：每个成员用自己的 radius =====
        @Override
        public float realRadius() {
            CombinedForceProjector b = (CombinedForceProjector) block;
            return (b.radius + phaseHeat * b.phaseRadiusBoost) * radscl;
        }

        // ===== 保持原版 absorbExplosion =====
        @Override
        public boolean absorbExplosion(float ex, float ey, float damage) {
            boolean absorb = !broken && Intersector.isInRegularPolygon(
                    ((CombinedForceProjector) block).sides, x, y, realRadius(),
                    ((CombinedForceProjector) block).shieldRotation, ex, ey);
            if (absorb) {
                absorbEffect.at(ex, ey);
                hit = 1f;
                setBuildup(Math.min(getBuildup() + damage * ((CombinedForceProjector) block).crashDamageMultiplier,
                        getComboMaxShield()));
                syncToLocal();
            }
            return absorb;
        }

        // ===== 保持原版 draw：每个成员独立绘制自己的护盾 =====
        @Override
        public void draw() {
            super.draw();
            syncToLocal();
            if (buildup > 0f) {
                Draw.alpha(buildup / ((CombinedForceProjector) block).shieldHealth * 0.75f);
                Draw.z(Layer.blockAdditive);
                Draw.blend(Blending.additive);
                Draw.rect(topRegion, x, y);
                Draw.blend();
                Draw.z(Layer.block);
                Draw.reset();
            }
            drawShield();
        }

        // ===== 保持原版 drawShield：每个成员独立绘制 =====
        @Override
        public void drawShield() {
            syncToLocal();
            if (!broken) {
                float radius = realRadius();
                if (radius > 0.001f) {
                    Draw.color(team.color, Color.white, Mathf.clamp(hit));
                    if (renderer.animateShields) {
                        Draw.z(Layer.shields + 0.001f * hit);
                        Fill.poly(x, y, ((CombinedForceProjector) block).sides, radius,
                                ((CombinedForceProjector) block).shieldRotation);
                    } else {
                        Draw.z(Layer.shields);
                        Lines.stroke(1.5f);
                        Draw.alpha(0.09f + Mathf.clamp(0.08f * hit));
                        Fill.poly(x, y, ((CombinedForceProjector) block).sides, radius,
                                ((CombinedForceProjector) block).shieldRotation);
                        Draw.alpha(1f);
                        Lines.poly(x, y, ((CombinedForceProjector) block).sides, radius,
                                ((CombinedForceProjector) block).shieldRotation);
                        Draw.reset();
                    }
                }
            }
            Draw.reset();
        }

        @Override
        public double sense(LAccess sensor) {
            if (sensor == LAccess.heat)
                return getBuildup();
            if (sensor == LAccess.shield)
                return getBroken() ? 0f : Math.max(getComboMaxShield() - getBuildup(), 0);
            return super.sense(sensor);
        }

        // ===== 物品/液体交互 =====
        @Override
        public boolean shouldAmbientSound() {
            // 禁用环境音循环，避免触发 SoundControl 环境音线程在 Android 上的
            // IllegalThreadStateException（Thread.start 崩溃）
            return false;
        }

        @Override
        public boolean acceptItem(Building source, Item item) {
            if (!block.hasItems)
                return false;
            boolean needed = ComboReflect.groupConsumesItem(this, item);
            return needed && items.get(item) < getMaximumAccepted(item); // 按种类检查：每种原料各有份额，先到的不堵死其它的：不再按种类各装满一份
        }

        @Override
        public int getMaximumAccepted(Item item) {
            return Math.max(comboTotalItemCap, 1);
        }

        @Override
        public void handleItem(Building source, Item item) {
            items.add(item, 1);
        }

        @Override
        public boolean acceptLiquid(Building source, Liquid liquid) {
            if (!block.hasLiquids)
                return false;
            if (source != null && source.liquids == liquids)
                return false;
            boolean needed = ComboReflect.groupConsumesLiquid(this, liquid);
            return needed && liquids.get(liquid) < comboTotalLiquidCap - 0.001f;
        }

        @Override
        public void handleLiquid(Building source, Liquid liquid, float amount) {
            if (amount <= 0.001f)
                return;
            float canAccept = Math.max(0f, comboTotalLiquidCap - liquids.get(liquid));
            float actual = Math.min(amount, canAccept);
            if (actual > 0.001f)
                liquids.add(liquid, actual);
            // FIX: 将未接收的液体退回源端，防止因 block.liquidCapacity=9999f 导致源端过度扣除
            float refund = amount - actual;
            if (refund > 0.001f && source != null && source.liquids != null && source.liquids != liquids)
                source.liquids.add(liquid, refund);
        }

        // ===== 显示面板 =====
        @Override
        public void display(Table table) {
          if (!ComboUi.detail()) { super.display(table); return; }
          // 面板每帧都会被调用：绝不能让异常抛回游戏（否则整个游戏崩，且面板只画一半）
          ComboUi.safe("combinedforceprojector:display", () -> displayInner(table));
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
                    String title = count > 1 ? "[accent]组合力场投影[] x" + count + "\n" + block.getDisplayName(tile)
                            : block.getDisplayName(tile);
                    t.labelWrap(title).left().width(160f).padLeft(4);
                }).growX().left();
                cont.row();
                if (team != mindustry.Vars.player.team())
                    return;

                Table barsTable = new Table();
                barsTable.left();
                barsTable.update(() -> {
                    barsTable.clearChildren();
                    barsTable.defaults().width(ComboUi.COMPOSITION_WIDTH).height(18f).pad(4);
                    buildComboBars(barsTable);
                });
                cont.add(barsTable).growX().left();
                cont.row();

                Table missingTable = new Table();
                missingTable.left();
                missingTable.update(() -> {
                    missingTable.clearChildren();
                    missingTable.defaults().pad(2);
                    LiquidModule sharedLiq = liquids;
                    if (sharedLiq == null) {
                        CombinedForceProjectorBuild l = leader();
                        if (l != null)
                            sharedLiq = l.liquids;
                    }
                    if (sharedLiq != null) {
                        for (Liquid liquid : cachedLiquids) {
                            if (sharedLiq.get(liquid) < 0.001f) {
                                missingTable.add(new ReqImage(liquid.uiIcon, () -> false)).size(iconMed);
                            }
                        }
                    }
                    if (items != null) {
                        for (Item item : cachedItems) {
                            if (items.get(item) < 1) {
                                missingTable.add(new ReqImage(item.uiIcon, () -> false)).size(iconMed);
                            }
                        }
                    }
                });
                if (missingTable.getChildren().size > 0) {
                    cont.add(missingTable).growX().left().padTop(4);
                    cont.row();
                }

                Table comboIO = new Table();
                comboIO.left();
                comboIO.update(() -> {
                    comboIO.clearChildren();
                    buildComboIO(comboIO);
                });
                cont.add(comboIO).growX().left();
            }).width(260f).left();
                }

        public void buildComboBars(Table table) {
            if (!Mathf.zero(block.health, 0.001f)) {
                final float h = health, mh = maxHealth;
                table.add(new Bar(() -> Core.bundle.get("stat.health", "Health") + " " + (int) Math.max(h, 0),
                        () -> Pal.health, () -> Mathf.clamp(h / mh)));
                table.row();
            }
            final float bs = getBuildup(), ms = getComboMaxShield();
            if (ms > 0.001f) {
                table.add(new Bar(
                        () -> "护盾 " + Strings.fixed(Math.max(ms - bs, 0), 0) + "/" + Strings.fixed(ms, 0),
                        () -> Pal.accent,
                        () -> getBroken() ? 0f : Math.max(0f, 1f - bs / ms)));
                table.row();
            }
            // 物品池 / 液体池 / 电力条挪到悬浮面板（用户要求 display() 只留组合体构成）；
            // 这里只留过程量条（血量 / 护盾）+ 下面的"缺料提示"。
        }

        public void buildComboIO(Table table) {
            table.left();
            ComboUi.addComposition(table, this, group().size);
        }

        // ===== 序列化 =====
        // 地图区里只写"原版那一份字节"（ForceBuild 写 broken/buildup/radscl/warmup/phaseHeat，
        // super.write 就是它），模组自己的字段（组长、组合盾的 buildup/broken）挪到
        // 自定义存档块 ComboSaveState —— 详见 ComboSaved。
        @Override
        public byte version() {
            return combine.saves.ComboSaveState.vanillaVersion(block);
        }

        @Override
        public void write(Writes write) {
            super.write(write);
        }

        // 存档先调 writeBase 写模块数据、后调 write —— "只有组长写真实模块"必须挂在 writeBase 上
        // （写在 write() 里来不及），否则每个成员各写一份整池，读档合并后数量 ×N。
        @Override
        public void writeBase(Writes write) {
            ItemModule savedItems = items;
            LiquidModule savedLiquids = liquids;
            if (combine.saves.ComboSaveState.isFollower(this, comboGroup)) {
                if (items != null)
                    items = new ItemModule();
                if (liquids != null)
                    liquids = new LiquidModule();
            }
            super.writeBase(write);
            items = savedItems;
            liquids = savedLiquids;
        }

        @Override
        public void writeCombo(Writes write) {
            Building leader = combine.saves.ComboSaveState.trueLeader(this, comboGroup);
            write.bool(leader != this);
            if (leader != this)
                write.i(leader.pos());
            write.f(getBuildup());
            write.bool(getBroken());
        }

        @Override
        public void read(Reads read, byte revision) {
            super.read(read, revision);
            if (revision >= 10) {
                applyLeader(read, true); // 旧档（≤2.6）：模组字段直接写在地图区里
                return;
            }
            comboDirty = true;
            comboTotalLiquidCap = ((CombinedForceProjector) block).baseLiquidCapacity;
            comboTotalItemCap = block.itemCapacity;
        }

        @Override
        public void readCombo(Reads read, byte revision) {
            // 新格式里"非组长"在存档里写的就是空模块，读档时整组已经被并成一份，
            // 这里不能再清空（清了就把并好的池子丢掉）。
            applyLeader(read, false);
        }

        void applyLeader(Reads read, boolean clearModules) {
            boolean hasLeader = read.bool();
            int leaderPos = hasLeader ? read.i() : -1;
            comboDirty = true;
            if (hasLeader && leaderPos != pos()) {
                pendingLeaderPos = leaderPos;
                if (clearModules && items != null)
                    items = new ItemModule();
                if (clearModules && liquids != null)
                    liquids = new LiquidModule();
            } else {
                pendingLeaderPos = -1;
                comboLeader = null;
            }
            setBuildup(read.f());
            setBroken(read.bool());
            comboTotalLiquidCap = ((CombinedForceProjector) block).baseLiquidCapacity;
            comboTotalItemCap = block.itemCapacity;
        }
    }
}
