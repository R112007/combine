package combine.production;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.input.InputProcessor;
import arc.input.KeyCode;
import arc.scene.ui.layout.Table;
import arc.scene.ui.layout.Scl;
import arc.struct.ObjectIntMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.core.World;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.input.Binding;
import mindustry.input.DesktopInput;
import mindustry.input.PlaceMode;
import mindustry.type.Item;
import mindustry.ui.Fonts;
import mindustry.ui.Styles;
import mindustry.world.Tile;

import static mindustry.Vars.*;

/**
 * 「矿物阴影」的框选流程（纯客户端；入口是 HUD 上那个浮标的子按钮，见 {@link combine.ui.ComboHudButton}）。
 *
 * <p>入口：HUD 浮标 → 展开的子按钮里的 {@code Icon.production} 那一个。
 * 拖框 → 松开就把框里面的**矿物地板**（{@code tile.drop() != null}）逐格取反，
 * 记进 {@link OreShadow}；阴影由 {@link OreShadow} 自己每帧画在地上。
 */
public class OreShadowPlacer {
  static boolean selecting = false;
  static boolean dragging = false;
  static int sx = -1, sy = -1, ex = -1, ey = -1;
  /** 正在拖这个框的手指（多点触控时只认起手的那一根）。 */
  static int boxPointer = -1;
  static final InputProcessor processor = new Processor();
  /** 每次松开框选后的一行摘要（画在框旁边，让玩家立刻看到 +/- 了多少格）。 */
  static @Nullable String lastResult;
  /** 混合矿框选后的选择面板；同一时间只保留一张。 */
  static @Nullable Table orePanel;

  public static boolean selecting() {
    return selecting;
  }

  public static void register() {
    if (headless)
      return;
    Events.run(Trigger.update, OreShadowPlacer::update);
    Events.run(Trigger.draw, OreShadowPlacer::drawOverlay);
    Events.on(WorldLoadEvent.class, e -> {
      closeOrePanel();
      selecting = false;
      dragging = false;
      sx = sy = ex = ey = -1;
      lastResult = null;
    });
  }

  public static void start() {
    if (headless || state == null || !state.isGame() || player == null || !player.isBuilder())
      return;
    // 同时启用 merge 时本入口不会注册（钻头改由 merge 提供），因此这里无需取消
    // merge 的炮台/工厂框选；单独加载 combine 时只有矿物阴影这一个框选流程。
    closeOrePanel();
    selecting = true;
    dragging = false;
    sx = sy = ex = ey = -1;
    boxPointer = -1;
    try {
      control.input.block = null;
      if (control.input instanceof DesktopInput di)
        di.mode = PlaceMode.none;
    } catch (Throwable ignored) {
    }
    ensureProcessor();
    // 【用户 2026-10-11】提示文字按平台分：手机只写手指怎么点，桌面只写鼠标/键盘
    ui.showInfoFade("[accent]矿物阴影[]：" + combine.util.ComboUi.hint(
        "按住左键拖框选矿物地板（只记有矿的格子；同一片再框一次 = 去掉阴影。右键/Esc 或再点一次这个按钮取消）",
        "单指拖框选矿物地板（只记有矿的格子；同一片再框一次 = 去掉阴影。再点一次这个按钮取消）"));
  }

  public static void cancel() {
    if (selecting)
      ui.showInfoFade("[lightgray]已取消矿物阴影框选");
    selecting = false;
    dragging = false;
    boxPointer = -1;
    sx = sy = ex = ey = -1;
  }

  static void toTiles(int screenX, int screenY) {
    var w = Core.input.mouseWorld(screenX, screenY);
    ex = World.toTile(w.x);
    ey = World.toTile(w.y);
  }

  /** 框选完成：把框里的矿物地板逐格取反。 */
  static void finish() {
    int x1 = Math.min(sx, ex), y1 = Math.min(sy, ey), x2 = Math.max(sx, ex), y2 = Math.max(sy, ey);
    selecting = false;
    dragging = false;
    boxPointer = -1;
    sx = sy = ex = ey = -1;

    ObjectIntMap<Item> ores = OreShadow.oresInArea(x1, y1, x2, y2);
    if (ores.size > 1) {
      showOrePanel(x1, y1, x2, y2, ores);
      return;
    }
    applyOreChoice(x1, y1, x2, y2, null);
  }

  /**
   * 框到多种矿时先让玩家选矿：全部矿物保持原行为，单种矿物只切换该矿种。
   * 面板关闭前不动阴影，避免玩家取消后仍然误加/误删一格。
   */
  static void showOrePanel(int x1, int y1, int x2, int y2, ObjectIntMap<Item> ores) {
    if (headless || ores == null || ores.size <= 1) {
      applyOreChoice(x1, y1, x2, y2, null);
      return;
    }
    try {
      closeOrePanel();
      Seq<Item> ordered = new Seq<>();
      for (Item item : ores.keys())
        if (item != null)
          ordered.add(item);
      ordered.sort(item -> item.id);

      Table panel = new Table();
      panel.name = "mergeOreChoiceDialog";
      panel.background(Styles.black6);
      panel.margin(10f);
      orePanel = panel;
      panel.add("[accent]选择矿物[]").left().row();
      panel.add("[lightgray]框里有 " + ordered.size + " 种矿物；选择本次要加入/移出阴影的矿物。[]")
          .width(390f).wrap().left().padTop(4f).row();

      int total = 0;
      for (Item item : ordered)
        total += ores.get(item, 0);
      panel.button("全部矿物（" + total + " 格）", Styles.flatt,
          () -> chooseOre(x1, y1, x2, y2, null))
          .width(390f).height(40f).padTop(6f).row();

      arc.scene.ui.layout.Table grid = new arc.scene.ui.layout.Table();
      int col = 0;
      for (Item item : ordered) {
        String name = item.localizedName == null ? item.name : item.localizedName;
        grid.button(name + "（" + ores.get(item, 0) + " 格）", Styles.flatt,
            () -> chooseOre(x1, y1, x2, y2, item))
            .width(190f).height(40f).pad(3f);
        if (++col % 2 == 0)
          grid.row();
      }
      panel.add(grid).row();
      panel.button("取消", Styles.flatt, OreShadowPlacer::closeOrePanel)
          .width(390f).height(38f).padTop(4f).row();
      panel.pack();
      float w = Core.scene == null || Core.scene.root == null ? Core.graphics.getWidth()
          : Core.scene.root.getWidth();
      float h = Core.scene == null || Core.scene.root == null ? Core.graphics.getHeight()
          : Core.scene.root.getHeight();
      panel.setPosition((w - panel.getWidth()) / 2f, (h - panel.getHeight()) / 2f);
      Core.scene.root.addChild(panel);
      panel.toFront();
    } catch (Throwable t) {
      Log.err("[merge] 矿物选择面板打开失败（按全部矿物处理）", t);
      orePanel = null;
      applyOreChoice(x1, y1, x2, y2, null);
    }
  }

  static void chooseOre(int x1, int y1, int x2, int y2, @Nullable Item item) {
    closeOrePanel();
    applyOreChoice(x1, y1, x2, y2, item);
  }

  static void applyOreChoice(int x1, int y1, int x2, int y2, @Nullable Item item) {
    int[] r = OreShadow.toggle(x1, y1, x2, y2, item);
    String oreName = item == null ? "全部矿物" : (item.localizedName == null ? item.name : item.localizedName);
    if (r[0] == 0 && r[1] == 0) {
      lastResult = "这个框里没有矿物地板";
      ui.showInfoFade("[lightgray]框里没有矿物地板（阴影只画在矿上），现在共 @ 格", OreShadow.size());
    } else {
      lastResult = "+" + r[0] + " / -" + r[1] + " 格";
      // 顺手告诉玩家"接下来怎么用"（按平台分开写）
      ui.showInfoFade("[accent]矿物阴影[] " + oreName + "：+" + r[0] + " 格、-" + r[1] + " 格，现在共 "
          + OreShadow.size() + " 格 —— " + combine.util.ComboUi.hint(
              "选钻头按住左键拖过阴影、松手就是一台 1x1 钻头",
              "选钻头点/拖过阴影格，按建造 ✓ 就是一台 1x1 钻头"));
    }
  }

  static void closeOrePanel() {
    Table panel = orePanel;
    orePanel = null;
    if (panel == null)
      return;
    try {
      panel.remove();
    } catch (Throwable ignored) {
    }
  }

  // ==================== 每帧 ====================

  static void update() {
    if (headless || Core.input == null)
      return;
    ensureProcessor();
    if (state == null || ui == null)
      return;
    if (!state.isGame() || player == null) {
      if (selecting)
        cancel();
      return;
    }
    if (!selecting)
      return;
    if (control.input != null && control.input.block != null) {
      cancel();
      return;
    }
    if (!player.isBuilder() || ui.chatfrag.shown() || Core.scene.hasKeyboard()) {
      cancel();
      return;
    }
    if (Core.input.keyTap(Binding.deselect) || Core.input.keyTap(Binding.clearBuilding)) {
      cancel();
      return;
    }
  }

  /** 我们的输入处理器必须是"第一个"（= 最先收到事件），否则框选时左键会去开枪/开面板。 */
  static void ensureProcessor() {
    try {
      var list = Core.input.getInputProcessors();
      if (list == null)
        return;
      if (!list.isEmpty() && list.first() == processor)
        return;
      list.remove(processor, true);
      list.insert(0, processor);
    } catch (Throwable ignored) {
    }
  }

  static class Processor implements InputProcessor {
    @Override
    public boolean touchDown(int screenX, int screenY, int pointer, KeyCode button) {
      if (!selecting)
        return false;
      if (overUi(screenX, screenY))
        return false;
      if (dragging && pointer != boxPointer)
        return true;
      if (button == KeyCode.mouseRight || button == KeyCode.mouseMiddle) {
        cancel();
        return true;
      }
      if (button != KeyCode.mouseLeft)
        return true;
      dragging = true;
      boxPointer = pointer;
      var w = Core.input.mouseWorld(screenX, screenY);
      sx = ex = World.toTile(w.x);
      sy = ey = World.toTile(w.y);
      return true;
    }

    @Override
    public boolean touchUp(int screenX, int screenY, int pointer, KeyCode button) {
      if (!selecting)
        return false;
      if (overUi(screenX, screenY))
        return false;
      if (dragging && pointer != boxPointer)
        return true;
      if (button != KeyCode.mouseLeft)
        return selecting;
      if (dragging) {
        toTiles(screenX, screenY);
        dragging = false;
        boxPointer = -1;
        finish();
        return true;
      }
      return !overUi(screenX, screenY);
    }

    @Override
    public boolean touchDragged(int screenX, int screenY, int pointer) {
      if (!selecting)
        return false;
      if (pointer != boxPointer)
        return true;
      if (overUi(screenX, screenY) && !dragging)
        return false;
      toTiles(screenX, screenY);
      return true;
    }

    /** 指针下面有没有 UI 元素（有就让给界面处理）。 */
    static boolean overUi(int screenX, int screenY) {
      try {
        return Core.scene != null && Core.scene.hasMouse(screenX, screenY);
      } catch (Throwable t) {
        return false;
      }
    }

    @Override
    public boolean keyDown(KeyCode keycode) {
      if (!selecting)
        return false;
      if (keycode == KeyCode.escape || keycode == KeyCode.q) {
        cancel();
        return true;
      }
      return false;
    }
  }

  // ==================== 绘制框 ====================

  static void drawOverlay() {
    if (headless || !selecting || sx < 0 || ex < 0)
      return;
    try {
      int x1 = Math.min(sx, ex), y1 = Math.min(sy, ey), x2 = Math.max(sx, ex), y2 = Math.max(sy, ey);
      float fx = (x1 - 0.5f) * tilesize, fy = (y1 - 0.5f) * tilesize;
      float fw = (x2 - x1 + 1) * tilesize, fh = (y2 - y1 + 1) * tilesize;
      int ore = 0;
      for (int y = y1; y <= y2; y++)
        for (int x = x1; x <= x2; x++) {
          Tile t = world.tile(x, y);
          if (t != null && t.drop() != null)
            ore++;
        }
      String text = "矿物阴影：" + ore + " 格矿物地板";
      // 【为什么这套画法是对的】用户 2026-10-09 报"框矿物的时候没有线条边框"，根因不是画法，
      // 而是 Main 里漏了 OreShadowPlacer.register() —— 缺了它，start() 照样能框（输入处理器是
      // start() 自己装的）、阴影也能落地，但 Trigger.draw 这条没挂，拖框时**什么框都不画**。
      // 补上注册后这套（和别的框选流程同款）在真客户端上正常显示。
      Draw.draw(Layer.overlayUI, () -> {
        Draw.color(Pal.accent, 0.22f);
        Fill.crect(fx, fy, fw, fh);
        Lines.stroke(2f);
        Draw.color(Pal.accentBack);
        Lines.rect(fx, fy - 1f, fw, fh);
        Draw.color(Pal.accent);
        Lines.rect(fx, fy, fw, fh);
        Draw.reset();

        var font = Fonts.outline;
        boolean ints = font.usesIntegerPositions();
        float z = Draw.z();
        font.setUseIntegerPositions(false);
        Draw.z(Layer.endPixeled);
        font.getData().setScale(1f / renderer.camerascale);
        font.setColor(Color.white);
        font.draw(text, Core.input.mouseWorldX() + 10f, Core.input.mouseWorldY() - 10f);
        font.getData().setScale(1f);
        font.setUseIntegerPositions(ints);
        Draw.z(z);
        Draw.reset();
      });
    } catch (Throwable t) {
      Log.err("[merge] 矿物阴影框绘制失败", t);
    }
  }
}


