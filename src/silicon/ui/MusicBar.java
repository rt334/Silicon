package silicon.ui;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.ScissorStack;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.scene.Element;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.ui.ImageButton;
import arc.scene.ui.TextButton;
import arc.scene.ui.Tooltip;
import arc.scene.ui.layout.Scl;
import arc.scene.ui.layout.Table;
import arc.struct.Seq;
import arc.util.Align;
import arc.util.Log;
import mindustry.game.EventType;
import mindustry.gen.Icon;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import silicon.audio.MusicPlayer;
import silicon.audio.MusicTrack;

/**
 * 常驻悬浮音乐控制条（默认屏幕右下角，可拖动到任意位置）。
 * - 收起态：单一音符图标按钮（Icon.music），点击展开为完整控制条。
 * - 展开态：播放/暂停、曲名、专辑作用域、进度条、下一曲、收起按钮。
 * 由于触发顺序，scene 切换（进/出游戏、菜单）会重建 scene 并清空 root，
 * 因此每帧检查条是否仍在当前 scene，脱落后自动重建。全局仅一个实例。
 * 位置在拖动后持久化到设置，跨会话记忆；按钮均用 iconfont / bundle 文字，避免 unicode 符号缺字。
 */
public class MusicBar {
    private static final String CFG_X = "musicbar.pos.x";
    /** 左上角锚点的「上边缘」坐标（阶段3 改为以左上角为基准；旧 CFG_Y_LEGACY 是左下角，仅用于一次性迁移） */
    private static final String CFG_TOP = "musicbar.pos.top";
    private static final String CFG_Y_LEGACY = "musicbar.pos.y";
    private static final String CFG_COLLAPSED = "musicbar.collapsed";
    /** 面板内边距（未缩放单位，与 Table.margin 一致） */
    private static final float BAR_MARGIN = 4f;
    /** 收起态按钮边长（Scl 单位）——面板尺寸必须 = 按钮 + 两侧 margin，否则按钮会溢出面板背景 */
    private static final float COLLAPSED_BTN = 40f;
    /** 文字按钮统一高度（Scl 单位）：与弹窗内的 BTN_H 一致，避免同一套 UI 里按钮高矮不一 */
    private static final float TEXT_BTN_H = 34f;
    /** 展开态面板宽度（Scl 单位）：曲名/进度行以 growX 铺满，长曲名在固定宽内滚动裁剪 */
    private static final float EXPANDED_WIDTH = 636f;
    /** 时长标签最小宽度（Scl 单位）：足够容纳「59:59 / 59:59」避免每秒跳宽，超长曲目再按真实字宽自动扩展 */
    private static final float TIME_MIN_WIDTH = 156f;
    /** 默认位置：贴左边缘（Scl 单位） */
    private static final float DEFAULT_LEFT = 8f;
    /** 默认位置：屏幕高度比例（≈ 用户当前所在位置，见 settings: pos.y=1147 于 1440 高、uiscale 150%） */
    private static final float DEFAULT_TOP_FRAC = 0.85f;
    private static Table bar;
    private static boolean initialized = false;
    private static boolean collapsed = true;
    private static int lastScreenW = -1;
    private static int lastScreenH = -1;
    /** 当前展开/收起态播放按钮的引用：供 MusicPlayer 每帧推送刷新（元素自身 update 不可靠，见 syncNow） */
    private static ImageButton playBtn;
    private static ImageButton collapsedBtn;
    private static ImageButton muteBtn;
    /** 当前悬浮条挂接的所有悬停提示：拖动开始/拆条时统一立即 hide，防止提示悬空残留在旧坐标 */
    private static final Seq<Tooltip> barTooltips = new Seq<>();
    /** 是否正处于拖动悬浮条过程中：为 true 时屏蔽一切悬停提示弹出 */
    private static boolean dragging = false;

    private MusicBar() {}

    public static void init() {
        if (initialized) return;
        initialized = true;
        collapsed = Core.settings.getBool(CFG_COLLAPSED, true);
        Events.run(EventType.Trigger.update, () -> {
            if (Core.scene == null || Core.scene.root == null) {
                detach();
                return;
            }
            if (bar != null && !bar.isDescendantOf(Core.scene.root)) {
                // scene 未真正变化但条被其它 UI 从 root 摘除：统一走 detach 同步清空按钮引用
                detach();
            }
            // 仅在游戏中且有玩家实体时显示（避免主菜单 player==null 时误播 NPE）
            if (!mindustry.Vars.state.isGame() || mindustry.Vars.player == null || !MusicPlayer.isEnabled()) {
                if (bar != null) {
                    diag("bar hidden: isGame=" + mindustry.Vars.state.isGame()
                            + " player=" + (mindustry.Vars.player != null)
                            + " enabled=" + MusicPlayer.isEnabled());
                    detach();
                }
                return;
            }
            int sw = Core.graphics.getWidth();
            int sh = Core.graphics.getHeight();
            if (bar == null) {
                build();
                lastScreenW = sw;
                lastScreenH = sh;
            } else {
                // 切窗口/失焦导致 touchUp 丢失时自动解除拖动锁并落盘，避免提示永久被屏蔽
                if (dragging && !Core.input.keyDown(KeyCode.mouseLeft)) {
                    dragging = false;
                    savePosition();
                }
                if (sw != lastScreenW || sh != lastScreenH) {
                    lastScreenW = sw;
                    lastScreenH = sh;
                    if (bar.getWidth() > sw - Scl.scl(8f) || bar.getHeight() > sh - Scl.scl(8f)) {
                        detach();
                        build();
                    } else {
                        clampBar();
                    }
                }
            }
        });
    }

    private static void build() {
        hideAllTooltips();
        barTooltips.clear();
        dragging = false;
        playBtn = null;
        collapsedBtn = null;
        muteBtn = null;
        bar = new Table();
        // 整条接收点击事件：防止点到空白背景/边距穿透到地图选建筑或下达单位指令，同时支持拖空白区移动
        bar.touchable = Touchable.enabled;
        // 悬浮条背景：半透明黑（black6 = 60% 黑），既保证按钮/文字对比度、又能透出后面的游戏画面
        // （grayPanel 是纯色 region，会精确铺满元素范围，所以「背景不能完全覆盖」只可能是元素被设得比内容小
        //  —— 两处尺寸都按下文修正过）
        bar.background(Styles.black6);
        bar.margin(BAR_MARGIN);
        // 展开态宽度（屏幕自适应，在下面 expanded 分支里按屏幕算）：声明在分支外，供 setSize 使用
        final float[] barW = {Scl.scl(EXPANDED_WIDTH)};

        if (collapsed) {
            // 收起态：播放中显示暂停、暂停中显示播放，颜色随状态高亮，悬停显示曲名
            ImageButton btn = new ImageButton(MusicPlayer.isPlaying() ? Icon.pause : Icon.play, playStyle(Styles.cleari));
            btn.resizeImage(26f);
            collapsedBtn = btn; // 供 MusicPlayer 每帧推送刷新（见 syncNow）
            applyPlayIcon(btn);
            playButtonFrameSync(btn);
            addBarTooltip(btn, t -> t.background(Styles.black6).margin(4f).label(MusicBar::collapsedTooltipText));
            bar.add(btn).size(COLLAPSED_BTN);
            makeDraggable(btn, () -> {
                collapsed = false;
                Core.settings.put(CFG_COLLAPSED, false);
                detach();
            });
            bar.pack();
            // 尺寸交给 pack() 决定：Cell.size 与 Table.margin 内部各自乘一次 Scl，手算面板边长容易单位写错，
            // 而且这里原本 setSize 之后又在展开/收起共用段被 pack() 覆盖，属于死代码。
        } else {
            // 展开态：整条 = 单列三行（按钮排 / 曲名+时间 / 进度条）。
            // 关键：每行都必须自己铺满整条宽度。旧实现把 11 个按钮直接排成 11 列，
            // 下面两行用 colspan(11) 去跨这些列，于是行宽被「按钮列宽之和」限制（≈516dp），
            // 而曲名行内容需要 ≈580dp（曲名 476 + 时间 96）→ 内容横向溢出面板右沿，
            // 表现为「背景不能完全覆盖」。改为按钮先装进子表，三行各自 growX，面板即精确覆盖内容。
            Table controls = new Table();
            controls.touchable = Touchable.enabled;
            ImageButton grip = new ImageButton(Icon.move, Styles.flati);
            grip.resizeImage(20f);
            addBarTooltip(grip, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipDrag", "Drag to move")));
            controls.add(grip).size(32f).pad(1f);
            makeDraggable(grip);
            ImageButton prevBtn = new ImageButton(Icon.leftOpen, Styles.cleari);
            prevBtn.resizeImage(18f);
            prevBtn.clicked(MusicPlayer::prev);
            addBarTooltip(prevBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.prev", "Prev")));
            controls.add(prevBtn).size(32f).pad(1f);
            // 快退（相对 -10s）：不可拖动曲目时同步禁用并压暗图标
            ImageButton rewindBtn = new ImageButton(Icon.leftSmall, seekBtnStyle(Icon.leftSmall));
            rewindBtn.resizeImage(18f);
            rewindBtn.update(() -> rewindBtn.setDisabled(!canSeekNow()));
            rewindBtn.clicked(() -> MusicPlayer.seekRelative(-10f));
            addBarTooltip(rewindBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipRewind", "Rewind 10s")));
            controls.add(rewindBtn).size(32f).pad(1f);

            // 播放/暂停
            ImageButton play = new ImageButton(MusicPlayer.isPlaying() ? Icon.pause : Icon.play, playStyle(Styles.flati));
            play.resizeImage(22f);
            playBtn = play; // 供 MusicPlayer 每帧推送刷新（见 syncNow）
            applyPlayIcon(play);
            addBarTooltip(play, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.playpause", "Play/Pause")));
            play.clicked(() -> {
                // 起播阶段（按钮画成暂停）点击也应当「暂停」，否则这一下反而又发起一次 resume
                if (MusicPlayer.isPlaying() || MusicPlayer.isStarting()) MusicPlayer.pause(); else MusicPlayer.resume();
                // 点击即同步图标/颜色（不依赖下一帧 update 才切换）
                applyPlayIcon(play);
            });
            // 每帧同步图标到当前播放态（兜底异步建源/暂停/停止路径，悬浮窗停止/开始按钮切换修复）
            playButtonFrameSync(play);
            controls.add(play).size(40f).pad(1f);

            // 快进（相对 +10s）：不可拖动曲目时同步禁用并压暗图标
            ImageButton forwardBtn = new ImageButton(Icon.rightSmall, seekBtnStyle(Icon.rightSmall));
            forwardBtn.resizeImage(18f);
            forwardBtn.update(() -> forwardBtn.setDisabled(!canSeekNow()));
            forwardBtn.clicked(() -> MusicPlayer.seekRelative(10f));
            addBarTooltip(forwardBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipForward", "Forward 10s")));
            controls.add(forwardBtn).size(32f).pad(1f);
            ImageButton nextBtn = new ImageButton(Icon.rightOpen, Styles.cleari);
            nextBtn.resizeImage(18f);
            nextBtn.clicked(MusicPlayer::next);
            addBarTooltip(nextBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.next", "Next")));
            controls.add(nextBtn).size(32f).pad(1f);

            // 倍速快捷循环按钮（覆盖 1/16–16x 对数档的常用子集）：0.25 / 0.5 / 1 / 1.5 / 2 / 4 / 8；非 1x 时高亮提示
            final float[] speeds = {0.25f, 0.5f, 1f, 1.5f, 2f, 4f, 8f};
            TextButton speedBtn = new TextButton(speedLabel(), Styles.flatBordert);
            speedBtn.getLabel().setWrap(false);
            speedBtn.getLabel().setEllipsis(false);
            speedBtn.setColor(Math.abs(MusicPlayer.speed() - 1f) > 0.01f ? Pal.accent : Color.white);
            addBarTooltip(speedBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipSpeed", "Click to cycle speed")));
            final String[] lastSpeed = {speedLabel()};
            speedBtn.update(() -> {
                String lbl = speedLabel();
                if (!lastSpeed[0].equals(lbl)) {
                    lastSpeed[0] = lbl;
                    speedBtn.setText(lbl);
                    speedBtn.setColor(Math.abs(MusicPlayer.speed() - 1f) > 0.01f ? Pal.accent : Color.white);
                }
            });
            speedBtn.clicked(() -> {
                float cur = MusicPlayer.speed();
                float next = speeds[0];
                for (float s : speeds) if (s > cur + 0.01f) { next = s; break; }
                MusicPlayer.setSpeed(next);
                lastSpeed[0] = speedLabel();
                speedBtn.setText(lastSpeed[0]);
                speedBtn.setColor(Math.abs(MusicPlayer.speed() - 1f) > 0.01f ? Pal.accent : Color.white);
            });
            controls.add(speedBtn).width(76f).height(TEXT_BTN_H).pad(1f);

            // 专辑作用域切换按钮：点按在「全部曲目」与各专辑/播放列表间轮换；限定作用域时高亮
            TextButton albumBtn = new TextButton(albumScopeLabel(), Styles.flatBordert);
            albumBtn.getLabel().setWrap(false);
            albumBtn.getLabel().setEllipsis(true);
            albumBtn.setColor(MusicPlayer.activeAlbum() != null ? Pal.accent : Color.white);
            addBarTooltip(albumBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipAlbum", "Click to switch album")));
            final String[] lastScope = {albumScopeLabel()};
            albumBtn.update(() -> {
                String lbl = albumScopeLabel();
                if (!lastScope[0].equals(lbl)) {
                    lastScope[0] = lbl;
                    albumBtn.setText(lbl);
                    albumBtn.setColor(MusicPlayer.activeAlbum() != null ? Pal.accent : Color.white);
                }
            });
            albumBtn.clicked(() -> {
                cycleAlbumScope();
                lastScope[0] = albumScopeLabel();
                albumBtn.setText(lastScope[0]);
                albumBtn.setColor(MusicPlayer.activeAlbum() != null ? Pal.accent : Color.white);
            });
            controls.add(albumBtn).width(112f).height(TEXT_BTN_H).pad(1f);

            // 循环模式快捷按钮：点击在 3 种模式间循环（顺序 / 随机 / 单曲循环）；非默认顺序模式时高亮
            TextButton loopBtn = new TextButton(loopModeLabel(), Styles.flatBordert);
            loopBtn.getLabel().setWrap(false);
            loopBtn.getLabel().setEllipsis(false);
            loopBtn.setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
            addBarTooltip(loopBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipLoop", "Click to cycle loop mode")));
            final String[] lastLoop = {loopModeLabel()};
            loopBtn.update(() -> {
                String lbl = loopModeLabel();
                if (!lastLoop[0].equals(lbl)) {
                    lastLoop[0] = lbl;
                    loopBtn.setText(lbl);
                    loopBtn.setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
                }
            });
            loopBtn.clicked(() -> {
                MusicPlayer.cycleLoopMode();
                lastLoop[0] = loopModeLabel();
                loopBtn.setText(lastLoop[0]);
                loopBtn.setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
            });
            controls.add(loopBtn).width(100f).height(TEXT_BTN_H).pad(1f);

            // 右端弹性留白：把静音、设置与收起按钮贴齐悬浮条右沿，与下方时间标签及进度条右端对齐
            controls.add().growX();

            // 一键静音 / 恢复音量按钮（独立 style 副本，静音时红色取消图标，正常时白色音符图标）
            ImageButton.ImageButtonStyle muteSt = new ImageButton.ImageButtonStyle(Styles.cleari);
            muteSt.imageChecked = null;
            ImageButton mBtn = new ImageButton(MusicPlayer.isMuted() ? Icon.cancel : Icon.music, muteSt);
            mBtn.resizeImage(18f);
            muteBtn = mBtn;
            applyMuteIcon(mBtn);
            final boolean[] lastMuted = {MusicPlayer.isMuted()};
            mBtn.update(() -> {
                boolean m = MusicPlayer.isMuted();
                if (m != lastMuted[0]) {
                    lastMuted[0] = m;
                    applyMuteIcon(mBtn);
                }
            });
            mBtn.clicked(() -> {
                MusicPlayer.toggleMute();
                lastMuted[0] = MusicPlayer.isMuted();
                applyMuteIcon(mBtn);
            });
            addBarTooltip(mBtn, t -> t.background(Styles.black6).margin(4f).label(
                    () -> MusicPlayer.isMuted() ? bundleOr("musicplayer.unmute", "Unmute") : bundleOr("musicplayer.mute", "Mute")));
            controls.add(mBtn).size(32f).pad(1f);

            // 设置按钮：打开音乐播放器设置页
            ImageButton settingsBtn = new ImageButton(Icon.settings, Styles.cleari);
            settingsBtn.resizeImage(18f);
            settingsBtn.clicked(MusicPlayerDialog::open);
            addBarTooltip(settingsBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.tipSettings", "Settings")));
            controls.add(settingsBtn).size(32f).pad(1f);

            // 收起（最小值化）
            ImageButton collapseBtn = new ImageButton(Icon.down, Styles.cleari);
            collapseBtn.resizeImage(18f);
            collapseBtn.clicked(() -> { collapsed = true; Core.settings.put(CFG_COLLAPSED, true); detach(); });
            addBarTooltip(collapseBtn, t -> t.background(Styles.black6).margin(4f).add(bundleOr("musicplayer.collapse", "Minimize")));
            controls.add(collapseBtn).size(32f).pad(1f);

            // 适配屏幕：展开条宽度 = 在「按钮排最小宽」与「600 Scl」之间取屏幕放得下的值。
            // 屏幕窄时按屏幕收窄（并让曲名可用宽跟着收窄），屏幕宽时保持 600 Scl 不变，
            // 这样大屏/小屏都不会出现「条比屏幕宽被顶到屏幕外」或「曲名行内容溢出面板」。
            barW[0] = Math.max(controls.getPrefWidth() + Scl.scl(BAR_MARGIN) * 2f,
                    Math.min(Scl.scl(EXPANDED_WIDTH), Core.graphics.getWidth() - Scl.scl(16f)));

            bar.add(controls).growX().height(40f).padBottom(2f);
            bar.row();
            // 曲名 + 当前/总时长：内嵌横向 Table，growX 铺满整条固定宽度 → 长曲名在条内滚动裁剪、不拉长整条
            Table infoRow = new Table();
            infoRow.touchable = Touchable.enabled;
            MarqueeLabel track = new MarqueeLabel(trackLabel(), Styles.outlineLabel);
            track.setColor(Color.white);
            // 曲名可用宽 = 条宽 - 右侧时长标签 - 横向边距（bar 左右 margin + infoRow 左右 pad + 时长 padLeft）：
            // 条宽随屏幕变化时同步收窄，配合 MarqueeLabel.getMinWidth()==0 绝不会把时长挤出面板
            track.maxPref = Math.max(Scl.scl(80f), barW[0] - Scl.scl(TIME_MIN_WIDTH) - Scl.scl(28f));
            // 曲名既可单击打开弹窗，也可直接按住拖动整条（>5dp 判定为拖动，不误弹设置窗）
            makeDraggable(track, MusicPlayerDialog::open);
            final String[] lastTrack = {trackLabel()};
            track.update(() -> {
                String lbl = trackLabel();
                if (!lastTrack[0].equals(lbl)) { lastTrack[0] = lbl; track.setText(lbl); }
            });
            // 进度条需与时间标签共享拖动状态：创建时间标签前先创建滑杆实例，时间标签拖动时预览拖动位置
            final arc.scene.ui.Slider previewSlider = seekSlider();
            // 曲名 growX 占满剩余（minWidth=0 允许随时让位给超长时长，超出自身宽度时由 MarqueeLabel 滚动裁剪）
            infoRow.add(track).growX().minWidth(0f).left();
            // 时长标签右对齐且列宽至少覆盖真实文本宽：避免默认左对齐 + 固定过窄导致文字向右溢出悬浮条边框
            final arc.scene.ui.Label timeLbl = new arc.scene.ui.Label("0:00 / --:--", Styles.outlineLabel) {
                @Override
                public float getPrefWidth() {
                    return Math.max(Scl.scl(TIME_MIN_WIDTH), super.getPrefWidth());
                }

                @Override
                public float getMinWidth() {
                    return getPrefWidth();
                }
            };
            timeLbl.setColor(Color.white);
            timeLbl.setAlignment(Align.right);
            final String[] lastTimeTxt = {"0:00 / --:--"};
            // 字号与曲名标签/按钮一致；转码/生成倒放 WAV 期间实时显示进度文案，避免一直停在 0:00 / --:--
            timeLbl.update(() -> {
                String decodeTxt = MusicPlayer.decodeProgressText();
                if (decodeTxt != null) {
                    if (!decodeTxt.equals(lastTimeTxt[0])) {
                        lastTimeTxt[0] = decodeTxt;
                        timeLbl.setText(decodeTxt);
                    }
                    return;
                }
                float len = MusicPlayer.trackLength();
                float cur;
                if (previewSlider.isDragging() && len > 0f && len < 12f * 3600f) {
                    cur = previewSlider.getValue() * len;
                } else {
                    cur = MusicPlayer.currentTime();
                }
                String txt = formatFloaterTime(cur, len);
                if (!txt.equals(lastTimeTxt[0])) {
                    lastTimeTxt[0] = txt;
                    timeLbl.setText(txt);
                }
            });
            infoRow.add(timeLbl).padLeft(8f).right();
            // 行高给足（44f 彻底避免上半部被裁），配合 MarqueeLabel 垂直居中
            bar.add(infoRow).growX().pad(2f, 6f, 2f, 6f).left().height(44f);

            bar.row();
            // 进度条（独立一行，加高并上下留白，避免滑杆圆钮越界遮挡上方曲名/按钮文字）
            bar.add(previewSlider).growX().height(24f).pad(3f, 6f, 3f, 6f);
            // 空白背景/边距/时间区也支持直接拖动（严格限定 targetActor，绝不干扰按钮与进度滑块）
            makeDraggableOnSurfaces(bar, bar, controls, infoRow, timeLbl);
        }

        bar.pack();
        if (!collapsed) {
            // 展开态用上面算好的**屏幕自适应宽度**（三行都是 growX，宽度不需要问内容要）。
            // 关键：绝不使用 bar.getPrefWidth()——只要哪个子元素的 pref 被算成异常大值，
            // 条就会宽到超过屏幕 → clampBar 把 x 顶到最小值、条体大部分在屏幕外
            // （实测 settings 里 pos.x=3、pos.top=1720）。三行高度也都显式固定
            // （按钮排 40 / 曲名行 44 / 进度条 24），因此 pref 高度同样是确定的，不会再被撑高。
            bar.setSize(barW[0], bar.getPrefHeight());
        }
        // 兜底：无论布局算出多大的 pref，面板都不许超过屏幕。否则 clampBar 会把它推到 y=2，
        // 条内第一行（按钮排）就被推到屏幕上方看不见 —— 表现成「整个悬浮条不见了」（实测出现过：
        // settings 里 pos.x 被夹到最小值 3、pos.top 高达 1720，说明算出的尺寸远超屏幕）。
        float maxW = Core.graphics.getWidth() - Scl.scl(8f);
        float maxH = Core.graphics.getHeight() - Scl.scl(8f);
        boolean abnormal = bar.getWidth() > maxW || bar.getHeight() > maxH;
        if (abnormal) {
            bar.setSize(Math.min(bar.getWidth(), maxW), Math.min(bar.getHeight(), maxH));
        }
        bar.validate();
        applyStoredPosition();
        Core.scene.root.addChild(bar);
        // 诊断：悬浮条布局参数写入独立追加文件（last_log.txt 每次启动都被覆盖，会冲掉现场证据）
        diag("build collapsed=" + collapsed + " abnormal=" + abnormal
                + " pref=" + bar.getPrefWidth() + "x" + bar.getPrefHeight()
                + " size=" + bar.getWidth() + "x" + bar.getHeight()
                + " at=" + bar.x + "," + bar.y
                + " screen=" + Core.graphics.getWidth() + "x" + Core.graphics.getHeight()
                + " scl=" + Scl.scl(1f)
                + " cfgX=" + Core.settings.getFloat(CFG_X, -1f) + " cfgTop=" + Core.settings.getFloat(CFG_TOP, -1f));
        diagBar();
    }

    /** 是否启用音乐条布局调试日志（默认关闭，避免正常游玩时在渲染线程同步追加磁盘文件） */
    static boolean debugLogEnabled() {
        return Core.settings != null && Core.settings.getBool("musicbar.debugLog", false);
    }

    /** 诊断输出（包内可见，弹窗也在用）：仅在开启 musicbar.debugLog 时输出 */
    static void diag(String msg) {
        if (!debugLogEnabled()) return;
        Log.info("[Music] bar " + msg);
        try {
            Core.files.local("silicon-musicbar.log").writeString(msg + "\n", true);
        } catch (Throwable ignored) {
        }
    }

    /** 诊断：逐个子元素记录 pref/size（两层），用于定位是谁把悬浮条撑爆的 */
    private static void diagBar() {
        if (!debugLogEnabled() || bar == null) return;
        try {
            for (arc.scene.Element e : bar.getChildren()) {
                diag("  child " + e.getClass().getSimpleName()
                        + " pref=" + e.getPrefWidth() + "x" + e.getPrefHeight()
                        + " size=" + e.getWidth() + "x" + e.getHeight());
                if (e instanceof Table) {
                    for (arc.scene.Element c : ((Table) e).getChildren()) {
                        diag("    child " + c.getClass().getSimpleName()
                                + " pref=" + c.getPrefWidth() + "x" + c.getPrefHeight()
                                + " size=" + c.getWidth() + "x" + c.getHeight());
                    }
                }
            }
        } catch (Throwable t) {
            diag("  dump failed: " + t);
        }
    }

    /**
     * 位置以**左上角**为锚点：{@code bar.x} = 左边缘，存储的 top = 上边缘（场景 y 向上，故 bar.y = top - height）。
     * 这样收起/展开切换时左上角不动，按钮不会因为高度变化而“跳”。
     * <p>
     * 迁移：旧版本存的是左下角 y，检测到旧键就保留其垂直位置并把 x 贴到左边缘（一次性迁移后删除旧键）。
     * 首次使用（两个键都没有）则用默认值：贴左边缘 + 屏幕高度 {@link #DEFAULT_TOP_FRAC} 处。
     */
    private static void applyStoredPosition() {
        float left;
        float top;
        if (Core.settings.has(CFG_TOP)) {
            left = Core.settings.has(CFG_X) ? Core.settings.getFloat(CFG_X) : Scl.scl(DEFAULT_LEFT);
            top = Core.settings.getFloat(CFG_TOP);
        } else if (Core.settings.has(CFG_Y_LEGACY)) {
            left = Scl.scl(DEFAULT_LEFT);
            top = Core.settings.getFloat(CFG_Y_LEGACY) + bar.getHeight();
            Core.settings.remove(CFG_Y_LEGACY);
            Core.settings.put(CFG_X, left);
            Core.settings.put(CFG_TOP, top);
        } else {
            left = Scl.scl(DEFAULT_LEFT);
            top = Core.graphics.getHeight() * DEFAULT_TOP_FRAC;
        }
        bar.setPosition(left, top - bar.getHeight());
        clampBar();
    }



    /** 同步播放/暂停按钮图标颜色到当前 isPlaying 状态（悬浮窗停止/开始按钮切换修复）。
     *  另加「启动中」态：转码/解封装期间 isPlaying 仍为 false，若只按 isPlaying 画，用户点了播放
     *  按钮会看到图标毫无变化（长曲解码要几秒甚至几十秒）——此时画暂停图标并压暗，表示已受理、正在起播。
     *  <p>
     *  <b>必须改 style 而不是子 Image</b>：arc 的 {@code ImageButton.draw()} 每帧先调 {@code updateImage()}，
     *  它会把子 Image 的 drawable / color 用 {@code style.imageUp / imageUpColor / imageChecked…} 重新覆盖一遍
     *  （反编译确认 {@code Image.setDrawable} 就在 updateImage 内）。所以此前所有
     *  {@code btn.getImage().setDrawable(...)} 都在下一帧被打回去——这就是「按钮图标永远不变」的真正原因。
     *  这些按钮在创建时都带了自己的一份 style 副本（{@link #playStyle}），改它不会影响别的按钮。
     */
    public static void applyPlayIcon(ImageButton btn) {
        boolean p = MusicPlayer.isPlaying();
        boolean starting = !p && MusicPlayer.isStarting();
        arc.scene.style.Drawable icon = (p || starting) ? Icon.pause : Icon.play;
        arc.graphics.Color color = p ? Pal.accent : (starting ? Color.lightGray : Color.white);
        // 1) 该按钮自己的 style 副本（draw 每帧从它取值）
        arc.scene.ui.ImageButton.ImageButtonStyle st = btn.getStyle();
        if (st != null) {
            st.imageUp = icon;
            st.imageOver = icon;
            st.imageDown = icon;
            st.imageUpColor = color;
            st.imageOverColor = color;
            st.imageDownColor = color;
        }
        // 2) 兜底：子 Image 也设一遍（arc 若在别的路径直接画子元素时同样正确）
        if (btn.getImage() != null) {
            btn.getImage().setDrawable(icon);
            btn.getImage().setColor(color);
        }
    }

    /** 给播放/暂停类按钮做一份**独立的 style 副本**：图标要动态改，而 Styles.flati/cleari 是全局共享的，
     *  直接改会污染所有用它的按钮。 */
    static arc.scene.ui.ImageButton.ImageButtonStyle playStyle(arc.scene.ui.ImageButton.ImageButtonStyle base) {
        arc.scene.ui.ImageButton.ImageButtonStyle st = new arc.scene.ui.ImageButton.ImageButtonStyle(base);
        st.imageUp = Icon.play; // 初始占位，随后由 syncPlayButton 按真实状态覆盖
        st.imageOver = st.imageUp;
        st.imageDown = st.imageUp;
        st.imageChecked = null;
        return st;
    }

    /** 同步静音按钮图标与颜色（改按钮自身 style 副本，防止 ImageButton.draw 覆写） */
    public static void applyMuteIcon(ImageButton btn) {
        if (btn == null) return;
        boolean muted = MusicPlayer.isMuted();
        arc.scene.style.Drawable ic = muted ? Icon.cancel : Icon.music;
        Color col = muted ? Color.scarlet : Color.white;
        ImageButton.ImageButtonStyle st = btn.getStyle();
        if (st != null) {
            st.imageUp = ic;
            st.imageOver = ic;
            st.imageDown = ic;
            st.imageUpColor = col;
            st.imageOverColor = col;
            st.imageDownColor = col;
        }
        if (btn.getImage() != null) {
            btn.getImage().setDrawable(ic);
            btn.getImage().setColor(col);
        }
    }

    /** 快退/快进图标按钮独立 style：禁用时明确压暗为深灰，避免仍显得可点击 */
    private static ImageButton.ImageButtonStyle seekBtnStyle(arc.scene.style.Drawable icon) {
        ImageButton.ImageButtonStyle st = new ImageButton.ImageButtonStyle(Styles.cleari);
        st.imageUp = icon;
        st.imageOver = icon;
        st.imageDown = icon;
        st.imageDisabled = icon;
        st.imageChecked = null;
        st.imageUpColor = Color.white;
        st.imageOverColor = Pal.accent;
        st.imageDownColor = Pal.accent;
        st.imageDisabledColor = Color.darkGray;
        return st;
    }

    /**
     * 由 {@link silicon.audio.MusicPlayer} 每帧直接推送刷新（不依赖元素自身的 update，见那边的注释）。
     * 收起/展开两个播放按钮与静音按钮都在这里统一刷，切换状态立刻反映到图标与颜色。
     */
    public static void syncNow() {
        if (playBtn != null) applyPlayIcon(playBtn);
        if (collapsedBtn != null) applyPlayIcon(collapsedBtn);
        if (muteBtn != null) applyMuteIcon(muteBtn);
    }

    /** 每帧把播放态同步到按钮图标（相比只在变化时更新，能兜底一切异步建源/暂停/停止路径） */
    private static void playButtonFrameSync(ImageButton btn) {
        btn.update(() -> applyPlayIcon(btn));
    }

    /** 悬浮条/弹窗共用的可拖动进度条（内联 update+changed 监听，返回构造好的 Slider）；
     *  带 A-B 区间高亮带：进度条上半透明色带标出 [A,B] 区间，便于区间重复可视化。
     *  抖动修复：只在「非拖动」且「目标值与上次显示值差异超过阈值(±0.0005)」时才 setValue，
     *  避免每帧原地重设同一/近似值导致滑杆指针反复跳动。 */
    private static arc.scene.ui.Slider seekSlider() {
        arc.scene.ui.Slider seekBar = new AbSlider();
        seekBar.setDisabled(true);
        final boolean[] userSeek = {false};
        final float[] lastShown = {Float.NEGATIVE_INFINITY};
        seekBar.update(() -> {
            float len = MusicPlayer.trackLength();
            // 修复：未知长度(-1)、异常大值(>12h)或该声源 seek 已被判不可靠时禁用拖动，
            // 防止外部歌曲进度跳到超高值/触发「播完→自动跳下一首」
            boolean ok = len > 0f && len < 12f * 3600f && !MusicPlayer.isSeekUnreliable();
            seekBar.setDisabled(!ok);
            if (ok && !userSeek[0] && !seekBar.isDragging()) {
                float target = MusicPlayer.currentTime() / len;
                if (Math.abs(target - lastShown[0]) > 0.0005f) {
                    userSeek[0] = true;
                    seekBar.setValue(target);
                    lastShown[0] = target;
                    userSeek[0] = false;
                }
            }
        });
        seekBar.changed(() -> {
            float len = MusicPlayer.trackLength();
            if (!userSeek[0] && len > 0f && len < 12f * 3600f && !MusicPlayer.isSeekUnreliable()) {
                userSeek[0] = true;
                MusicPlayer.seek(seekBar.getValue() * len);
                lastShown[0] = seekBar.getValue();
                userSeek[0] = false;
            }
        });
        return seekBar;
    }

    /** 当前声源是否允许拖动/快进退（已知有效时长且 seek 可靠） */
    static boolean canSeekNow() {
        float len = MusicPlayer.trackLength();
        return len > 0f && len < 12f * 3600f && !MusicPlayer.isSeekUnreliable();
    }

    /** 带 A-B 区间高亮带的进度滑块：在轨道上叠一层半透明色带标出区间范围（无区间时不画） */
    static class AbSlider extends arc.scene.ui.Slider {
        AbSlider() {
            super(0f, 1f, 0.001f, false);
        }

        @Override
        public void draw() {
            // 先画滑块本体（背景/旋钮），再叠 A-B 色带与端点刻度：反过来的话色带会被滑杆背景的九宫格盖住
            // （审查指出 sliderBack 中间透明、边框不透明，画在下面时会显得断断续续）。
            super.draw();
            float len = MusicPlayer.trackLength();
            if (len <= 0f) return;
            float pad = Scl.scl(4f);
            float trackW = Math.max(0f, this.width - pad * 2f);
            if (trackW <= 0f) return;
            float mid = this.y + this.height / 2f;
            float a = MusicPlayer.abA();
            float b = MusicPlayer.abB();
            float alpha = parentAlpha * color.a;
            if (MusicPlayer.hasAb()) {
                float lo = Mathf.clamp(Math.min(a, b) / len, 0f, 1f);
                float hi = Mathf.clamp(Math.max(a, b) / len, 0f, 1f);
                if (hi > lo) {
                    float x0 = this.x + pad + lo * trackW;
                    float x1 = this.x + pad + hi * trackW;
                    float th = Math.max(Scl.scl(3f), Math.min(Scl.scl(6f), this.height * 0.5f));
                    float tickW = Math.max(1.5f, Scl.scl(2f));
                    float tickH = Math.min(this.height, th + Scl.scl(6f));
                    Draw.color(Pal.accent, 0.45f * alpha);
                    Fill.crect(x0, mid - th / 2f, x1 - x0, th);
                    Draw.color(Pal.accent, 0.9f * alpha);
                    Fill.crect(x0 - tickW / 2f, mid - tickH / 2f, tickW, tickH);
                    Fill.crect(x1 - tickW / 2f, mid - tickH / 2f, tickW, tickH);
                    Draw.reset();
                }
            } else if (a >= 0f || b >= 0f) {
                float mark = a >= 0f ? a : b;
                float frac = Mathf.clamp(mark / len, 0f, 1f);
                float mx = this.x + pad + frac * trackW;
                float tickW = Math.max(1.5f, Scl.scl(2f));
                float tickH = Math.min(this.height, Scl.scl(10f));
                Draw.color(Pal.accent, 0.85f * alpha);
                Fill.crect(mx - tickW / 2f, mid - tickH / 2f, tickW, tickH);
                Draw.reset();
            }
        }
    }

    /**
     * 长曲名「循环显示」滚动标签：文本超出自身宽度时自动横向滚动（无缝回绕），
     * 超出则剪裁到自身区域；文本长度未超出时不滚动、行为等同普通 Label。
     * - maxPref（0=不限）：限制 getPrefWidth 的上限，使 cell 占满可用宽度又不把 Table 撑长，
     *   且只有文本真的超过「可用宽度」才开始滚动（解决「长度足够却仍滚动」的问题）。
     * - 「有空间还循环」修复：滚动判定与周期一律用「真实文本宽」realWidth()（super.getPrefWidth()），
     *   而不是被 maxPref 截断后的 getPrefWidth()——否则 maxPref<真宽时周期按截断值算，
     *   副本重叠/截断造成「名字不全」，且长名仍触发滚动。
     * - 滚动间隙加大，进入副本与离开副本之间存在干净空白，避免相邻被遮挡。
     */
    static class MarqueeLabel extends arc.scene.ui.Label {
        public float maxPref = 0f;
        private float scroll = 0f;
        private final Vec2 tmpStagePos = new Vec2();
        private final Vec2 tmpStageEnd = new Vec2();
        private final Rect tmpClip = new Rect();
        /** 滚动回绕间隙（48dp 更易读） */
        private static final float GAP = 48f;

        MarqueeLabel(CharSequence text, LabelStyle style) {
            super(text, style);
            setWrap(false);
            setEllipsis(false);
            // 左对齐并垂直居中：长曲名从左边缘稳定起滚，短曲名不会在单元格中央左右跳动
            setAlignment(Align.left);
        }

        @Override
        public void setText(CharSequence newText) {
            if (!textEquals(newText)) {
                scroll = 0f;
            }
            super.setText(newText);
        }

        @Override
        public float getMinWidth() {
            // 滚动裁剪标签本身可压缩到任意宽度，避免把同行右侧时长标签挤出容器边框
            return 0f;
        }

        @Override
        public float getPrefWidth() {
            float p = super.getPrefWidth();
            return maxPref > 0f ? Math.min(p, maxPref) : p;
        }

        /** 真实文本渲染宽（不经过 maxPref 截断），用于滚动周期/判定，保证长名完整循环 */
        private float realWidth() {
            return super.getPrefWidth();
        }

        @Override
        public void act(float delta) {
            super.act(delta);
            if (Float.isNaN(delta) || Float.isInfinite(delta)) return;
            delta = Math.min(delta, 0.1f);
            if (Float.isNaN(scroll) || Float.isInfinite(scroll)) scroll = 0f;
            float cw = this.width;
            float gw = Scl.scl(4f);
            float real = realWidth();
            if (cw > Scl.scl(1f) && real > cw + gw) {
                // 真实文本溢出 → 以「真实文本宽 + 间隙」为周期持续滚动，实现无缝全名循环
                scroll = (scroll + delta * Scl.scl(36f)) % (real + Scl.scl(GAP));
            } else {
                scroll = 0f;
            }
        }

        @Override
        public void draw() {
            float cw = this.width;
            if (cw <= Scl.scl(1f) || this.height <= 0f) return;
            float tw = realWidth();
            if (tw <= cw + 0.5f) {
                super.draw();
                return;
            }
            boolean shouldScroll = tw > cw + Scl.scl(4f);
            float ox = this.x;
            float period = tw + Scl.scl(GAP);
            float ph = shouldScroll ? (scroll % period) : 0f;
            Draw.flush();
            // 裁剪矩形必须是**舞台/屏幕坐标**：两端点都经 localToStageCoordinates 变换，
            // 这样在 Dialog 缩放打开/关闭动画期间也不会因 scale!=1 导致裁剪框错位。
            localToStageCoordinates(tmpStagePos.set(0f, 0f));
            localToStageCoordinates(tmpStageEnd.set(cw, this.height));
            float clipX = Math.min(tmpStagePos.x, tmpStageEnd.x);
            float clipY = Math.min(tmpStagePos.y, tmpStageEnd.y);
            float clipW = Math.abs(tmpStageEnd.x - tmpStagePos.x);
            float clipH = Math.abs(tmpStageEnd.y - tmpStagePos.y);
            if (clipW <= 0.5f || clipH <= 0.5f) return;
            tmpClip.set(clipX, clipY, clipW, clipH);
            if (!ScissorStack.push(tmpClip)) return;
            try {
                if (shouldScroll) {
                    this.x = ox - ph;
                    super.draw();
                    this.x = ox - ph + period;
                    super.draw();
                } else {
                    super.draw();
                }
            } finally {
                this.x = ox;
                Draw.flush();
                ScissorStack.pop();
            }
        }
    }

    /**
     * 给悬浮条内元素挂受控悬停提示：
     * - 按下鼠标（touchDown）即刻隐藏提示，彻底解决「拖动移动」等提示在拖动后悬空残留在旧坐标；
     * - 拖动进行中（dragging）拒绝 enter/mouseMoved 触发新提示，避免拖到边缘滑过其他按钮时闪出提示；
     * - 统一登记到 barTooltips，拆条或起拖时全部 hide。
     */
    private static void addBarTooltip(Element target, Cons<Table> builder) {
        Tooltip tip = new Tooltip(builder) {
            @Override
            public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button) {
                hide();
                return false;
            }

            @Override
            public void enter(InputEvent event, float x, float y, int pointer, Element fromActor) {
                if (dragging) return;
                super.enter(event, x, y, pointer, fromActor);
            }

            @Override
            public boolean mouseMoved(InputEvent event, float x, float y) {
                if (dragging) {
                    hide();
                    return false;
                }
                return super.mouseMoved(event, x, y);
            }
        };
        barTooltips.add(tip);
        target.addListener(tip);
    }

    /** 立即隐藏当前悬浮条上所有正在显示或待显示的悬停提示 */
    private static void hideAllTooltips() {
        for (int i = 0; i < barTooltips.size; i++) {
            try {
                barTooltips.get(i).hide();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 给元素挂拖动监听（用于收起态音符按钮与曲名标签：既能拖动也能单击）：
     *  - 仅响应左键且锁定单个 pointer，防止右键或双指触控劫持拖动；
     *  - 累计位移超过 5dp 才进入拖动；使用绝对抓取偏移（grabOffset）定位，撞边后回拉绝不脱手偏位；
     *  - 未达阈值则视为单击并触发 onClick。
     */
    private static void makeDraggable(Element target, Runnable onClick) {
        target.addListener(new InputListener() {
            float startX, startY;
            float grabOffsetX, grabOffsetY;
            boolean dragged;
            int activePointer = -1;

            @Override
            public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (button != KeyCode.mouseLeft || bar == null) return false;
                if (activePointer != -1 && activePointer != pointer && Core.input.keyDown(KeyCode.mouseLeft)) return false;
                activePointer = pointer;
                startX = e.stageX;
                startY = e.stageY;
                grabOffsetX = e.stageX - bar.x;
                grabOffsetY = e.stageY - bar.y;
                dragged = false;
                hideAllTooltips();
                return true;
            }

            @Override
            public void touchDragged(InputEvent e, float x, float y, int pointer) {
                if (pointer != activePointer || bar == null) return;
                float thresh = Scl.scl(5f);
                if (!dragged) {
                    float dx = e.stageX - startX;
                    float dy = e.stageY - startY;
                    if (dx * dx + dy * dy < thresh * thresh) return;
                    dragged = true;
                    dragging = true;
                    hideAllTooltips();
                    bar.toFront();
                }
                setBarPosition(e.stageX - grabOffsetX, e.stageY - grabOffsetY);
            }

            @Override
            public void touchUp(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (pointer != activePointer) return;
                activePointer = -1;
                dragging = false;
                if (bar == null) return;
                if (dragged) {
                    savePosition();
                } else if (onClick != null) {
                    onClick.run();
                }
            }
        });
    }

    /** 给拖动把手挂拖动监听：按下即记录绝对抓取偏移并隐藏提示，拖动时 1:1 紧跟指针且撞边不偏位 */
    private static void makeDraggable(Element target) {
        makeDraggableInternal(target, null);
    }

    /** 仅当点击命中指定非交互区域（如面板空白底/时间行）时触发拖动，绝不抢占按钮或滑块 */
    private static void makeDraggableOnSurfaces(Element host, Element... surfaces) {
        makeDraggableInternal(host, surfaces);
    }

    private static void makeDraggableInternal(Element target, Element[] allowedTargets) {
        target.addListener(new InputListener() {
            float grabOffsetX, grabOffsetY;
            int activePointer = -1;

            @Override
            public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (button != KeyCode.mouseLeft || bar == null) return false;
                if (allowedTargets != null) {
                    boolean matched = false;
                    for (Element s : allowedTargets) {
                        if (e.targetActor == s) {
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) return false;
                }
                if (activePointer != -1 && activePointer != pointer && Core.input.keyDown(KeyCode.mouseLeft)) return false;
                activePointer = pointer;
                grabOffsetX = e.stageX - bar.x;
                grabOffsetY = e.stageY - bar.y;
                dragging = true;
                hideAllTooltips();
                bar.toFront();
                return true;
            }

            @Override
            public void touchDragged(InputEvent e, float x, float y, int pointer) {
                if (pointer != activePointer || bar == null) return;
                hideAllTooltips();
                setBarPosition(e.stageX - grabOffsetX, e.stageY - grabOffsetY);
            }

            @Override
            public void touchUp(InputEvent e, float x, float y, int pointer, KeyCode button) {
                if (pointer != activePointer) return;
                activePointer = -1;
                dragging = false;
                if (bar == null) return;
                savePosition();
            }
        });
    }

    /** 夹取悬浮条 X 坐标到 [margin, max(margin, screenW - barW - margin)] */
    static float clampBarX(float targetX, float barW, float screenW, float margin) {
        float maxX = Math.max(margin, screenW - barW - margin);
        return Mathf.clamp(targetX, margin, maxX);
    }

    /** 以左上角上边缘为基准夹取悬浮条 Y 坐标（场景 y 向上） */
    static float clampBarY(float targetY, float barH, float screenH, float margin) {
        float minTop = margin + barH;
        float maxTop = Math.max(minTop, screenH - margin);
        float top = Mathf.clamp(targetY + barH, minTop, maxTop);
        return top - barH;
    }

    /** 直接设置悬浮条位置并夹取到屏幕可视区（采用绝对抓取定位，避免撞边后增量偏移） */
    private static void setBarPosition(float targetX, float targetY) {
        if (bar == null) return;
        float m = Scl.scl(2f);
        float x = clampBarX(targetX, bar.getWidth(), Core.graphics.getWidth(), m);
        float y = clampBarY(targetY, bar.getHeight(), Core.graphics.getHeight(), m);
        bar.setPosition(x, y);
    }

    /** 以左上角为基准夹取：x ∈ [m, w-width-m]，top ∈ [m+height, h-m]（场景 y 向上） */
    private static void clampBar() {
        if (bar == null) return;
        setBarPosition(bar.x, bar.y);
    }

    /** 持久化当前位置（左上角锚点：x + 上边缘） */
    private static void savePosition() {
        if (bar == null) return;
        Core.settings.put(CFG_X, bar.x);
        Core.settings.put(CFG_TOP, bar.y + bar.getHeight());
    }

    /** 移除当前控制条：下次 update 依据 collapsed 重建 */
    private static void detach() {
        hideAllTooltips();
        barTooltips.clear();
        dragging = false;
        if (bar == null) return;
        bar.remove();
        bar = null;
        playBtn = null;
        collapsedBtn = null;
        muteBtn = null;
    }

    /** 重置悬浮条位置到默认：贴左边缘 + 屏幕高度 {@link #DEFAULT_TOP_FRAC} 处（清除记忆位置设置） */
    public static void resetPosition() {
        Core.settings.remove(CFG_X);
        Core.settings.remove(CFG_TOP);
        Core.settings.remove(CFG_Y_LEGACY);
        detach();
    }

    /** Arc GlyphLayout 颜色标记转义：仅转义 '[' 为 '[['（']]' 不会解码回 ']'，会多出一个方括号） */
    static String escapeMarkup(String s) {
        return s == null ? "" : s.replace("[", "[[");
    }

    static String bundleOr(String key, String fallback) {
        try {
            if (Core.bundle != null && Core.bundle.has(key)) return Core.bundle.get(key);
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static String collapsedTooltipText() {
        MusicTrack curTrack = MusicPlayer.currentTrack();
        if (curTrack == null || curTrack.name == null || curTrack.name.isEmpty()) {
            return bundleOr("musicplayer.none", "(none)");
        }
        return escapeMarkup(curTrack.name);
    }

    private static String trackLabel() {
        MusicTrack t = MusicPlayer.currentTrack();
        if (t == null) {
            return bundleOr("musicplayer.none", "(none)");
        }
        String safe = escapeMarkup(t.name);
        String base = MusicPlayer.isPlaying() ? "[accent]> " + safe + "[]" : safe;
        String lyric = MusicPlayer.currentLyricLine();
        if (lyric != null && !lyric.isEmpty()) {
            return base + "   [lightgray]| " + escapeMarkup(lyric) + "[]";
        }
        return base;
    }

    private static String albumScopeLabel() {
        if (MusicPlayer.isPlaylistScope()) {
            return bundleOr("musicplayer.playlist", "Playlist");
        }
        if (MusicPlayer.isFavoritesScope()) {
            return bundleOr("musicplayer.favorites", "Favorites");
        }
        if (MusicPlayer.isRecentScope()) {
            return bundleOr("musicplayer.recent", "Recent");
        }
        String active = MusicPlayer.activeAlbum();
        if (active == null) {
            return bundleOr("musicplayer.allAlbums", "All Tracks");
        }
        // 问题3：不显示「专辑：」前缀，按钮直接显示专辑名，避免冗余前缀
        return escapeMarkup(active);
    }

    /** 悬浮条当前/总时长文本；未知时长显示 0:00 */
    private static String formatFloaterTime(float cur, float len) {
        if (Float.isNaN(cur) || Float.isInfinite(cur)) cur = 0f;
        if (Float.isNaN(len) || Float.isInfinite(len)) len = -1f;
        return MusicPlayer.formatTimeSimple(cur) + " / " + (len > 0f ? MusicPlayer.formatTimeSimple(len) : "--:--");
    }

    /** 悬浮条倍速按钮文字：当前倍速（整数倍省略小数，小数为两位） */
    private static String speedLabel() {
        float s = MusicPlayer.speed();
        if (Math.abs(s - 1f) < 0.001f) return "1x";
        if (Math.abs(s - Math.round(s)) < 0.001f) return Math.round(s) + "x";
        return String.format(java.util.Locale.US, "%.2fx", s);
    }

    /** 悬浮条循环按钮文字：当前循环模式（3 种：顺序 / 随机 / 单曲循环，缺键回退） */
    private static String loopModeLabel() {
        try { String v = Core.bundle.get("musicplayer.loopmode." + MusicPlayer.loopMode()); return v != null && !v.contains("??") ? v : ("loop" + MusicPlayer.loopMode()); } catch (Exception e) { return "loop" + MusicPlayer.loopMode(); }
    }

    /** 在「全部曲目」、「播放列表」、「收藏」、「最近」与各专辑间轮换激活作用域（点按悬浮条专辑按钮） */
    private static void cycleAlbumScope() {
        arc.struct.Seq<String> scopes = new arc.struct.Seq<>();
        scopes.add((String) null);
        if (MusicPlayer.playlist().size > 0 || MusicPlayer.isPlaylistScope()) {
            scopes.add(MusicPlayer.PLAYLIST_SCOPE);
        }
        if (MusicPlayer.favorites().size > 0 || MusicPlayer.isFavoritesScope()) {
            scopes.add(MusicPlayer.FAVORITES_SCOPE);
        }
        if (MusicPlayer.recentTracks().size > 0 || MusicPlayer.isRecentScope()) {
            scopes.add(MusicPlayer.RECENT_SCOPE);
        }
        arc.struct.Seq<MusicPlayer.Album> albums = MusicPlayer.albums();
        for (int i = 0; i < albums.size; i++) {
            scopes.add(albums.get(i).name);
        }
        if (scopes.size <= 1) return;
        String active = MusicPlayer.activeAlbum();
        int idx = 0;
        for (int i = 0; i < scopes.size; i++) {
            String s = scopes.get(i);
            if ((active == null && s == null) || (active != null && active.equals(s))) {
                idx = i;
                break;
            }
        }
        String next = scopes.get((idx + 1) % scopes.size);
        MusicPlayer.setActiveAlbum(next);
    }
}
