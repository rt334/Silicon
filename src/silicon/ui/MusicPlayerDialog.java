package silicon.ui;

import arc.Core;
import arc.graphics.Color;
import arc.input.KeyCode;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.ui.CheckBox;
import arc.scene.ui.ImageButton;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.Slider;
import arc.scene.ui.TextButton;
import arc.scene.ui.TextField;
import arc.scene.ui.Tooltip;
import arc.scene.ui.layout.Table;
import arc.scene.ui.layout.Scl;
import arc.struct.Seq;
import arc.util.Align;
import mindustry.gen.Icon;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import silicon.audio.MusicAlbumShare;
import silicon.audio.MusicLibraryUtils;
import silicon.audio.MusicLyrics;
import silicon.audio.MusicNetwork;
import silicon.audio.MusicPlayer;
import silicon.audio.MusicTrack;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 音乐播放器弹窗：完整的播放控制 + 曲目库管理。
 * 入口：设置菜单「音乐播放器」按钮、快捷键、悬浮条展开。
 */
public class MusicPlayerDialog extends BaseDialog {
    private static MusicPlayerDialog instance;

    /** 弹窗内文字按钮的统一高度（原来各处 30/32/34/36/38/40/48 混用，同一界面上按钮大小不一） */
    private static final float BTN_H = 34f;

    private Table trackTable;
    private Table scopeActionBar;
    private Table batchBarHost;
    private arc.scene.ui.Label countLbl;
    private int lastCountTotal = -1;
    private int lastCurrentIndex = -2;
    private int lastPlaylistSize = -1;
    private int lastFavSize = -1;
    private int lastRecentSize = -1;
    private int lastReceivedAlbums = -1;
    /** 曲库排序模式与来源/状态筛选模式 */
    private int sortMode = MusicLibraryUtils.SORT_DEFAULT;
    private int filterMode = MusicLibraryUtils.FILTER_ALL;
    /** 主播放/暂停按钮与静音按钮引用：供 MusicPlayer 每帧推送刷新（元素自身 update 不可靠，见 MusicBar.syncNow 注释） */
    private ImageButton ppBtn;
    private ImageButton dlgMuteBtn;

    /** 由 MusicPlayer 每帧调用：把播放/起播态与静音态直接刷到按钮上（弹窗没开时是无害的空操作）。
     *  图标同步交给 {@link MusicBar#applyPlayIcon} / {@link MusicBar#applyMuteIcon}：改的是按钮**自己的 style 副本**——
     *  arc 的 ImageButton.draw() 每帧会用 style.imageUp 覆盖子 Image，光改子元素不生效（已实测）。 */
    public static void syncPlayButtonNow() {
        MusicPlayerDialog d = instance;
        if (d == null || !d.isShown() || d.getScene() != Core.scene) return;
        if (d.ppBtn != null) MusicBar.applyPlayIcon(d.ppBtn);
        if (d.dlgMuteBtn != null) MusicBar.applyMuteIcon(d.dlgMuteBtn);
    }
    /** 当前视图作用域（null = 全部曲目，PLAYLIST_SCOPE / FAVORITES_SCOPE / RECENT_SCOPE 或自定义专辑名） */
    private String filterAlbum = null;
    private String filterText = "";
    /** 列表多选模式及已勾选的曲目 hash 集合（保持勾选顺序） */
    private boolean multiSelectMode = false;
    private final LinkedHashSet<String> multiSelected = new LinkedHashSet<>();
    /** 当前曲目列表中可见且本地可用的曲目 hash（供“全选”使用） */
    private final Seq<String> visibleSelectableHashes = new Seq<>();

    private boolean isViewingPlaylist() {
        return MusicPlayer.PLAYLIST_SCOPE.equals(filterAlbum);
    }

    private boolean isViewingFavorites() {
        return MusicPlayer.FAVORITES_SCOPE.equals(filterAlbum);
    }

    private boolean isViewingRecent() {
        return MusicPlayer.RECENT_SCOPE.equals(filterAlbum);
    }

    private boolean isViewingCustomAlbum() {
        return filterAlbum != null && !MusicPlayer.isSpecialScope(filterAlbum);
    }

    private void exitMultiSelect() {
        multiSelectMode = false;
        multiSelected.clear();
    }

    private static void showToast(String msg) {
        if (msg == null || msg.isEmpty()) return;
        try {
            if (mindustry.Vars.ui != null && mindustry.Vars.ui.hudfrag != null) {
                mindustry.Vars.ui.hudfrag.showToast(msg);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 弹窗内文字按钮的**统一格式**：flatBordert + 默认字号（不加 setFontScale）+ 关换行/省略号。
     * <p>
     * 之前每个按钮各写各的：循环/倒放/重置位置 单独设了 0.9 字号（文字明显比停止/添加曲目小），
     * 高度也在 30~48 之间散落。凡「普通动作按钮」一律走这里，避免再出现同类不一致。
     * 专辑名按钮例外：长名必须裁剪，调用后自行 setEllipsis(true)。
     */
    private static TextButton textBtn(String label, Runnable action) {
        TextButton b = new TextButton(label, Styles.flatBordert);
        b.getLabel().setWrap(false);
        b.getLabel().setEllipsis(false);
        if (action != null) b.clicked(action);
        return b;
    }

    /**
     * 创建带独立染色样式的图标按钮：Arc 的 ImageButton.draw() 每帧会用 style.imageUpColor /
     * imageDisabledColor 覆盖子 Image 的颜色，直接调 btn.getImage().setColor(...) 在共享
     * Styles.cleari 上会在首帧被刷回纯白。独立 style 副本可保证高亮/灰显/禁用态真实可见。
     */
    private static ImageButton tintedIconBtn(arc.scene.style.Drawable icon, Color color, Color disabledColor, float iconSize) {
        ImageButton.ImageButtonStyle st = new ImageButton.ImageButtonStyle(Styles.cleari);
        st.imageUp = icon;
        st.imageOver = icon;
        st.imageDown = icon;
        st.imageDisabled = icon;
        st.imageChecked = null;
        st.imageUpColor = color != null ? color : Color.white;
        st.imageOverColor = Color.white;
        st.imageDownColor = Pal.accent;
        st.imageDisabledColor = disabledColor != null ? disabledColor : Color.darkGray;
        ImageButton btn = new ImageButton(icon, st);
        btn.resizeImage(iconSize);
        if (btn.getImage() != null) btn.getImage().setColor(st.imageUpColor);
        return btn;
    }

    /** 主控制区快退/快进按钮独立 style（基于 Styles.flati，禁用时明确压暗为深灰） */
    private static ImageButton.ImageButtonStyle flatSeekStyle(arc.scene.style.Drawable icon) {
        ImageButton.ImageButtonStyle st = new ImageButton.ImageButtonStyle(Styles.flati);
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

    public static void open() {
        if (Core.scene == null) return;
        if (instance != null && instance.isShown() && instance.getScene() == Core.scene) {
            // 如果上层正开着子模态框（导入/删除确认等），F9 不要覆盖或重建它
            if (Core.scene.getDialog() != null && Core.scene.getDialog() != instance) return;
            instance.hide();
            return;
        }
        if (instance == null) {
            instance = new MusicPlayerDialog();
        }
        instance.rebuild();
        instance.show();
    }

    /** 下载完成/分块收齐/收到分享专辑后刷新显示：弹窗开着则重建操作栏与曲目行，无需重开弹窗 */
    public static void refreshIfOpen() {
        if (instance != null && instance.isShown() && instance.getScene() == Core.scene) {
            instance.rebuildScopeActionBar();
            instance.rebuildRows();
        }
    }

    private MusicPlayerDialog() {
        super(Core.bundle.get("musicplayer.title"));
        addCloseButton();
    }

    private void rebuild() {
        cont.clearChildren();
        cont.top();
        // 内容区铺底色：defaultDialog 的背景是 Tex.windowEmpty（只画边框、中间不铺底），
        // 各内部面板之间/之外的空白会透出游戏画面——即「背景不能完全覆盖」。
        // 用**半透明**黑（black6 = 60% 黑）铺满内容区：既盖住露底，又能透出后面的游戏画面，
        // 与游戏里其它悬浮/弹窗面板观感一致（此前一版用的是不透明的 grayPanel）。
        cont.background(Styles.black6);

        // —— 顶部「现在播放」面板（实时刷新：状态/曲名随播放变化自动更新） ——
        cont.table(now -> {
            now.background(Styles.grayPanel);
            now.margin(12f);
            now.defaults().top();

            // 左侧：状态图标圆盘（支持直接点击切换播放/暂停）
            final arc.scene.ui.Image[] disc = new arc.scene.ui.Image[1];
            now.table(d -> {
                d.background(Styles.grayPanelDark);
                d.margin(9f);
                d.touchable = arc.scene.event.Touchable.enabled;
                d.clicked(this::togglePlay);
                d.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(
                        MusicBar.bundleOr("musicplayer.playpause", "Play/Pause"))));
                disc[0] = new arc.scene.ui.Image(MusicPlayer.isPlaying() ? Icon.pause : Icon.play);
                disc[0].setSize(Scl.scl(24f));
                disc[0].setColor(MusicPlayer.isPlaying() ? Pal.accent : Color.lightGray);
                d.add(disc[0]).size(24f).color(MusicPlayer.isPlaying() ? Pal.accent : Color.lightGray);
            }).padRight(14f);

            // 右侧：状态标题 + 曲名 + 同步歌词行
            final arc.scene.ui.Label[] stateLbl = new arc.scene.ui.Label[1];
            final MusicBar.MarqueeLabel[] nameLbl = new MusicBar.MarqueeLabel[1];
            final arc.scene.ui.Label[] lyricLbl = new arc.scene.ui.Label[1];
            now.table(info -> {
                info.defaults().left();
                stateLbl[0] = new arc.scene.ui.Label(MusicPlayer.isPlaying()
                                ? Core.bundle.get("musicplayer.playing")
                                : Core.bundle.get("musicplayer.play"),
                        Styles.outlineLabel);
                stateLbl[0].setColor(MusicPlayer.isPlaying() ? Pal.accent : Color.lightGray);
                info.add(stateLbl[0]);
                info.row();
                nameLbl[0] = new MusicBar.MarqueeLabel(nowPlayingLabel(), Styles.outlineLabel);
                nameLbl[0].setColor(MusicPlayer.isPlaying() ? Color.white : Color.lightGray);
                float namePx = Math.min(Scl.scl(460f), Core.graphics.getWidth() * 0.28f);
                nameLbl[0].maxPref = namePx;
                info.add(nameLbl[0]).growX().minWidth(0f).height(26f).padRight(6f);
                info.row();
                lyricLbl[0] = new arc.scene.ui.Label("", Styles.defaultLabel);
                lyricLbl[0].setColor(Color.lightGray);
                lyricLbl[0].setFontScale(0.86f);
                lyricLbl[0].setWrap(false);
                lyricLbl[0].setEllipsis(true);
                info.add(lyricLbl[0]).growX().minWidth(0f).height(22f).padTop(1f);
            }).growX().minWidth(0f);

            // 右端：查看同步歌词按钮（有 .lrc 歌词时高亮）
            TextButton lrcBtn = textBtn(MusicBar.bundleOr("musicplayer.lyricsBtn", "Lyrics"), this::lyricsDialog);
            lrcBtn.update(() -> {
                boolean has = MusicPlayer.isLyricsEnabled() && !MusicPlayer.currentLyrics().isEmpty();
                lrcBtn.setColor(has ? Pal.accent : Color.lightGray);
            });
            now.add(lrcBtn).width(78f).height(BTN_H).right().padLeft(6f);

            // 每帧刷新状态、曲名与当前同步歌词行
            final String[] lastNow = {""};
            final String[] lastLyric = {""};
            now.update(() -> {
                boolean playing = MusicPlayer.isPlaying();
                boolean starting = !playing && MusicPlayer.isStarting();
                String key = (playing ? "P" : starting ? "T" : "S") + "|" + nowPlayingLabel();
                if (!key.equals(lastNow[0])) {
                    lastNow[0] = key;
                    disc[0].setDrawable(playing || starting ? Icon.pause : Icon.play);
                    disc[0].setColor(playing ? Pal.accent : Color.lightGray);
                    stateLbl[0].setText(playing ? Core.bundle.get("musicplayer.playing")
                            : starting ? Core.bundle.get("musicplayer.decoding")
                            : Core.bundle.get("musicplayer.play"));
                    stateLbl[0].setColor(playing ? Pal.accent : Color.lightGray);
                    nameLbl[0].setText(nowPlayingLabel());
                    nameLbl[0].setColor(playing ? Color.white : Color.lightGray);
                }
                String lrc = MusicPlayer.currentLyricLine();
                String showLrc = (lrc != null && !lrc.isEmpty()) ? MusicBar.escapeMarkup(lrc) : "";
                if (!showLrc.equals(lastLyric[0])) {
                    lastLyric[0] = showLrc;
                    lyricLbl[0].setText(showLrc);
                }
            });
        }).growX().padBottom(8f).row();

        // —— 播放进度条（可拖动选进度） ——
        cont.table(seek -> {
            seek.background(Styles.grayPanelDark);
            seek.margin(4f, 8f, 4f, 8f);
            seek.defaults().left();
            final arc.scene.ui.Label time = new arc.scene.ui.Label("0:00 / --:--", Styles.outlineLabel) {
                @Override
                public float getPrefWidth() {
                    return Math.max(Scl.scl(156f), super.getPrefWidth());
                }

                @Override
                public float getMinWidth() {
                    return getPrefWidth();
                }
            };
            time.setColor(Color.white);
            // 最小宽 156dp（稳定容纳 m:ss / m:ss 与「解码中 100%」不每秒跳宽），超长时长可按真实字宽扩展防裁切
            seek.add(time).left();
            Slider seekBar = new MusicBar.AbSlider();
            seekBar.setDisabled(true);
            final boolean[] userSeek = {false};
            final float[] lastShown = {Float.NEGATIVE_INFINITY};
            final String[] lastTimeTxt = {"0:00 / --:--"};
            seekBar.update(() -> {
                float len = MusicPlayer.trackLength();
                // 修复：未知长度(-1)、异常大值(>12h)或该声源 seek 已被判不可靠时禁用拖动
                boolean hasLen = len > 0f && len < 12f * 3600f && !MusicPlayer.isSeekUnreliable();
                // 已知时长即可拖动（播放/暂停皆可）；拖动中不刷新值避免回跳摇动，拖动时时间标签预览拖动位置
                seekBar.setDisabled(!hasLen);
                if (hasLen) {
                    float cur = seekBar.isDragging() ? seekBar.getValue() * len : MusicPlayer.currentTime();
                    String s = MusicPlayer.decodeProgressText();
                    if (s == null) s = formatTime(cur, len);
                    if (!s.equals(lastTimeTxt[0])) {
                        lastTimeTxt[0] = s;
                        time.setText(s);
                    }
                    // 抖动修复：非拖动且与上次显示值差异超过阈值才重设，避免每帧原地重设导致指针抖动
                    if (!userSeek[0] && !seekBar.isDragging()) {
                        float target = cur / len;
                        if (Math.abs(target - lastShown[0]) > 0.0005f) {
                            userSeek[0] = true;
                            seekBar.setValue(target);
                            lastShown[0] = target;
                            userSeek[0] = false;
                        }
                    } else if (seekBar.isDragging()) {
                        lastShown[0] = seekBar.getValue();
                    }
                } else {
                    // 未知/超大时长：显示当前进度 / --:--，与悬浮条文案一致，避免 0:00/0:00 误导
                    String s = MusicPlayer.decodeProgressText();
                    if (s == null) s = formatTime(MusicPlayer.currentTime(), len);
                    if (!s.equals(lastTimeTxt[0])) {
                        lastTimeTxt[0] = s;
                        time.setText(s);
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
            seek.add(seekBar).growX().padLeft(10f);
        }).growX().padBottom(4f).row();

        // —— 主控制条：上一首 / 快退 / 播放暂停 / 快进 / 下一首（图标按钮，高度统一） ——
        cont.table(ctrl -> {
            ctrl.button(Icon.leftOpen, Styles.flati, MusicPlayer::prev)
                    .growX().height(48f).padRight(2f);
            ImageButton rewindBtn = new ImageButton(Icon.leftSmall, flatSeekStyle(Icon.leftSmall));
            rewindBtn.resizeImage(22f);
            rewindBtn.update(() -> rewindBtn.setDisabled(!MusicBar.canSeekNow()));
            rewindBtn.clicked(() -> MusicPlayer.seekRelative(-10f));
            ctrl.add(rewindBtn).growX().height(48f).pad(2f);
            ImageButton pp = new ImageButton(MusicPlayer.isPlaying() ? Icon.pause : Icon.play, MusicBar.playStyle(Styles.flati));
            ppBtn = pp; // 供 MusicPlayer 每帧推送刷新（见 syncPlayButtonNow）
            pp.resizeImage(26f);
            MusicBar.applyPlayIcon(pp);
            // 每帧经由 applyPlayIcon 同步按钮 style 副本，避免 ImageButton.draw() 覆盖子 Image
            pp.update(() -> MusicBar.applyPlayIcon(pp));
            pp.clicked(this::togglePlay);
            ctrl.add(pp).growX().height(48f).pad(2f);
            ImageButton forwardBtn = new ImageButton(Icon.rightSmall, flatSeekStyle(Icon.rightSmall));
            forwardBtn.resizeImage(22f);
            forwardBtn.update(() -> forwardBtn.setDisabled(!MusicBar.canSeekNow()));
            forwardBtn.clicked(() -> MusicPlayer.seekRelative(10f));
            ctrl.add(forwardBtn).growX().height(48f).pad(2f);
            ctrl.button(Icon.rightOpen, Styles.flati, MusicPlayer::next)
                    .growX().height(48f).padLeft(2f);
        }).growX().padTop(2f).row();

        // —— 专辑 / 播放列表筛选栏 ——
        // 专辑多时（8~10 个以上）横排放不下：整行会越推越宽、把弹窗挤出屏幕。
        // 这里把这一行放进**横向可滚动**的 ScrollPane（纵向禁用），专辑再多也只是横向滚动。
        if (isViewingCustomAlbum() && MusicPlayer.findAlbum(filterAlbum) == null) {
            filterAlbum = null;
        }
        Table albumsRow = new Table();
        {
            Table albumsFilter = albumsRow;
            albumsFilter.background(Styles.grayPanel);
            albumsFilter.margin(3f, 6f, 3f, 6f);
            // 「全部曲目」按钮
            TextButton all = textBtn(Core.bundle.get("musicplayer.allAlbums"), null);
            all.update(() -> all.setColor(filterAlbum == null ? Pal.accent : Color.lightGray));
            all.clicked(() -> {
                filterAlbum = null;
                exitMultiSelect();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            albumsFilter.add(all).width(100f).height(BTN_H).pad(1f);

            // 「播放列表 (N)」按钮
            final int[] shownPlCount = {-1};
            TextButton plBtn = textBtn(playlistTabLabel(), null);
            plBtn.update(() -> {
                plBtn.setColor(isViewingPlaylist() ? Pal.accent : Color.white);
                int c = MusicPlayer.playlist().size;
                if (c != shownPlCount[0]) {
                    shownPlCount[0] = c;
                    plBtn.setText(playlistTabLabel());
                }
            });
            plBtn.clicked(() -> {
                filterAlbum = MusicPlayer.PLAYLIST_SCOPE;
                exitMultiSelect();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            albumsFilter.add(plBtn).width(120f).height(BTN_H).pad(1f);

            // 「收藏 (N)」按钮
            final int[] shownFavCount = {-1};
            TextButton favBtn = textBtn(favoritesTabLabel(), null);
            favBtn.update(() -> {
                favBtn.setColor(isViewingFavorites() ? Pal.accent : Color.white);
                int c = MusicPlayer.favorites().size;
                if (c != shownFavCount[0]) {
                    shownFavCount[0] = c;
                    favBtn.setText(favoritesTabLabel());
                }
            });
            favBtn.clicked(() -> {
                filterAlbum = MusicPlayer.FAVORITES_SCOPE;
                exitMultiSelect();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            albumsFilter.add(favBtn).width(108f).height(BTN_H).pad(1f);

            // 「最近 (N)」按钮
            final int[] shownRecCount = {-1};
            TextButton recBtn = textBtn(recentTabLabel(), null);
            recBtn.update(() -> {
                recBtn.setColor(isViewingRecent() ? Pal.accent : Color.white);
                int c = MusicPlayer.recentTracks().size;
                if (c != shownRecCount[0]) {
                    shownRecCount[0] = c;
                    recBtn.setText(recentTabLabel());
                }
            });
            recBtn.clicked(() -> {
                filterAlbum = MusicPlayer.RECENT_SCOPE;
                exitMultiSelect();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            albumsFilter.add(recBtn).width(108f).height(BTN_H).pad(1f);

            // 各自定义专辑标签
            Seq<MusicPlayer.Album> albums = MusicPlayer.albums();
            for (int i = 0; i < albums.size; i++) {
                MusicPlayer.Album a = albums.get(i);
                final String name = a.name;
                TextButton b = textBtn(MusicBar.escapeMarkup(a.name), null);
                b.getLabel().setEllipsis(true); // 专辑名可能很长：这一处需要裁剪（唯一例外）
                b.update(() -> b.setColor(name.equals(filterAlbum) ? Pal.accent : Color.white));
                b.clicked(() -> {
                    filterAlbum = name;
                    exitMultiSelect();
                    rebuildScopeActionBar();
                    rebuildBatchBar();
                    rebuildRows();
                });
                albumsFilter.add(b).width(96f).height(BTN_H).pad(1f);
            }
        }
        ScrollPane albumScroll = new ScrollPane(albumsRow, Styles.defaultPane);
        albumScroll.setScrollingDisabled(false, true); // 允许横向滚动、禁止纵向
        albumScroll.setFadeScrollBars(false);
        cont.add(albumScroll).growX().height(BTN_H + 12f).padTop(6f).row();

        // —— 歌单 / 专辑上下文操作条（横向可滚，适配不同分辨率） ——
        scopeActionBar = new Table();
        scopeActionBar.left();
        rebuildScopeActionBar();
        ScrollPane actionScroll = new ScrollPane(scopeActionBar, Styles.defaultPane);
        actionScroll.setScrollingDisabled(false, true);
        actionScroll.setFadeScrollBars(true);
        cont.add(actionScroll).growX().height(BTN_H + 10f).padTop(2f).row();

        // —— 音量 / 倍速（两个并排面板均分一行；2026-09-03 移除独立音高面板：Soloud 无独立音调控制、
        //    变速不变调需引入 ffmpeg，故只保留一个「倍速」控制，变速即变调，自然声学） ——
        cont.table(analog -> {
            analog.defaults().pad(2f).uniformX();
            // 音量面板（0–200%，100% 居中；左侧图标可一键静音/恢复音量）
            analog.table(vp -> {
                vp.background(Styles.grayPanel);
                vp.margin(6f);
                vp.defaults().pad(2f);
                ImageButton.ImageButtonStyle muteStyle = new ImageButton.ImageButtonStyle(Styles.cleari);
                muteStyle.imageChecked = null;
                ImageButton muteBtn = new ImageButton(MusicPlayer.isMuted() ? Icon.cancel : Icon.music, muteStyle);
                muteBtn.resizeImage(16f);
                dlgMuteBtn = muteBtn;
                MusicBar.applyMuteIcon(muteBtn);
                muteBtn.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).label(
                        () -> MusicPlayer.isMuted()
                                ? MusicBar.bundleOr("musicplayer.unmute", "Unmute")
                                : MusicBar.bundleOr("musicplayer.mute", "Mute"))));
                muteBtn.clicked(() -> {
                    MusicPlayer.toggleMute();
                    MusicBar.applyMuteIcon(muteBtn);
                });
                vp.add(muteBtn).size(24f).padRight(2f);
                vp.add(Core.bundle.get("musicplayer.volume")).left().padRight(4f);
                Slider vol = new Slider(0f, 200f, 1f, false);
                final boolean[] syncingVol = {false};
                vol.setValue(MusicPlayer.volume() * 100f);
                final int[] lastVolPct = {Math.round(vol.getValue())};
                final boolean[] lastMutedState = {MusicPlayer.isMuted()};
                final arc.scene.ui.Label volVal = new arc.scene.ui.Label(
                        lastMutedState[0] ? MusicBar.bundleOr("musicplayer.mutedShort", "Muted") : pctText(lastVolPct[0]),
                        Styles.outlineLabel);
                volVal.setColor(lastMutedState[0] ? Color.scarlet : Color.white);
                vol.update(() -> {
                    float target = MusicPlayer.volume() * 100f;
                    if (!vol.isDragging() && Math.abs(vol.getValue() - target) > 0.5f) {
                        syncingVol[0] = true;
                        vol.setValue(target);
                        syncingVol[0] = false;
                    }
                    int curPct = Math.round(vol.getValue());
                    boolean curMuted = MusicPlayer.isMuted();
                    if (curPct != lastVolPct[0] || curMuted != lastMutedState[0]) {
                        lastVolPct[0] = curPct;
                        lastMutedState[0] = curMuted;
                        MusicBar.applyMuteIcon(muteBtn);
                        if (curMuted) {
                            volVal.setText(MusicBar.bundleOr("musicplayer.mutedShort", "Muted"));
                            volVal.setColor(Color.scarlet);
                        } else {
                            volVal.setText(pctText(curPct));
                            volVal.setColor(Color.white);
                        }
                    }
                });
                vol.changed(() -> {
                    if (!syncingVol[0]) {
                        if (MusicPlayer.isMuted() && vol.getValue() > 0f) MusicPlayer.setMuted(false);
                        MusicPlayer.setVolume(vol.getValue() / 100f);
                    }
                });
                vp.add(vol).growX().minWidth(90f);
                vp.add(volVal).width(58f).right().padLeft(4f);
            }).growX();
            // 倍速面板
            analog.table(sp -> {
                sp.background(Styles.grayPanel);
                sp.margin(6f);
                sp.defaults().pad(2f);
                arc.scene.ui.Image spdIcon = new arc.scene.ui.Image(Icon.rightSmall);
                spdIcon.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.tipSpeedRange", "Speed 1/16-16x"))));
                sp.add(spdIcon).size(14f).padRight(2f);
                sp.add(Core.bundle.get("musicplayer.speed")).left().padRight(4f);
                Slider spd = new Slider(0f, 1f, 0.001f, false);
                final boolean[] syncingSpd = {false};
                spd.setValue(speedToCursor(MusicPlayer.speed()));
                final String[] lastSpdTxt = {formatSpeed(cursorToSpeed(spd.getValue()))};
                final arc.scene.ui.Label spdVal = new arc.scene.ui.Label(lastSpdTxt[0], Styles.outlineLabel);
                spdVal.setColor(Color.white);
                spd.update(() -> {
                    float targetCursor = speedToCursor(MusicPlayer.speed());
                    if (!spd.isDragging() && Math.abs(spd.getValue() - targetCursor) > 0.0015f) {
                        syncingSpd[0] = true;
                        spd.setValue(targetCursor);
                        syncingSpd[0] = false;
                    }
                    String s = formatSpeed(cursorToSpeed(spd.getValue()));
                    if (!s.equals(lastSpdTxt[0])) {
                        lastSpdTxt[0] = s;
                        spdVal.setText(s);
                    }
                });
                spd.changed(() -> {
                    if (!syncingSpd[0]) MusicPlayer.setSpeed(cursorToSpeed(spd.getValue()));
                });
                sp.add(spd).growX().minWidth(90f);
                sp.add(spdVal).width(58f).right().padLeft(4f);
            }).growX();
        }).growX().padTop(2f).row();

        // —— A-B 区间（区间重复）：设 A / 设 B / 清除 + 区间状态与范围 ——
        cont.table(abRow -> {
            abRow.background(Styles.grayPanel);
            abRow.margin(5f, 8f, 5f, 8f);
            abRow.defaults().pad(2f);
            arc.scene.ui.Image abIcon = new arc.scene.ui.Image(Icon.book);
            abIcon.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.ab", "A-B Loop"))));
            abRow.add(abIcon).size(14f).padRight(2f);
            abRow.add(Core.bundle.get("musicplayer.ab")).left().padRight(4f);
            final arc.scene.ui.Label abStatus = new arc.scene.ui.Label(abStatusText(), Styles.outlineLabel);
            abStatus.setColor(MusicPlayer.hasAb() ? Pal.accent : Color.lightGray);
            abStatus.setWrap(false);
            abStatus.setEllipsis(true);
            final String[] lastAbTxt = {abStatusText()};
            abStatus.update(() -> {
                // 仅内容/状态变化时更新（每帧 setText 触发整弹窗重排=按钮抖动）
                String t = abStatusText();
                if (!t.equals(lastAbTxt[0])) {
                    lastAbTxt[0] = t;
                    abStatus.setText(t);
                    abStatus.setColor(MusicPlayer.hasAb() ? Pal.accent : Color.lightGray);
                }
            });
            abRow.add(abStatus).growX().minWidth(0f).left().padLeft(2f);
            TextButton abA = textBtn(Core.bundle.get("musicplayer.abSetA"), () -> MusicPlayer.setAbA(MusicPlayer.currentTime()));
            abRow.add(abA).height(BTN_H).width(80f);
            TextButton abB = textBtn(Core.bundle.get("musicplayer.abSetB"), () -> MusicPlayer.setAbB(MusicPlayer.currentTime()));
            abRow.add(abB).height(BTN_H).width(80f);
            TextButton abC = textBtn(Core.bundle.get("musicplayer.abClear"), MusicPlayer::clearAb);
            abRow.add(abC).height(BTN_H).width(78f);
        }).growX().padTop(2f).row();

        // —— 底部：循环模式 / 倒放 / 停止 / 添加曲目 / 定时停止 / 远端音源（横向可滚，适配窄屏） ——
        Table bottom = new Table();
        bottom.left();
        {
            arc.scene.ui.Image botIcon = new arc.scene.ui.Image(Icon.music);
            botIcon.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.tipControls", "Playback Controls"))));
            bottom.add(botIcon).size(14f).padRight(4f);
            TextButton loop = textBtn(loopModeText(), null);
            loop.getLabel().setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
            // 点击即更新文案（固定宽 100f 容纳「单曲循环」/「Repeat 1」，3 档切换不致按钮忽大忽小）
            loop.clicked(() -> {
                MusicPlayer.cycleLoopMode();
                loop.setText(loopModeText());
                loop.getLabel().setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
            });
            // 外部改变循环模式时（悬浮条上的循环按钮）也要跟着变，否则弹窗里会停在旧文案
            final String[] lastLoopTxt = {loopModeText()};
            loop.update(() -> {
                String txt = loopModeText();
                if (!lastLoopTxt[0].equals(txt)) {
                    lastLoopTxt[0] = txt;
                    loop.setText(txt);
                    loop.getLabel().setColor(MusicPlayer.loopMode() != MusicPlayer.LOOP_SEQUENTIAL ? Pal.accent : Color.white);
                }
            });
            bottom.add(loop).width(100f).height(BTN_H).pad(2f);

            TextButton rev = textBtn(Core.bundle.get("musicplayer.reverse"), MusicPlayer::toggleReverse);
            rev.update(() -> rev.getLabel().setColor(MusicPlayer.isReverse() ? Pal.accent : Color.white));
            bottom.add(rev).width(80f).height(BTN_H).pad(2f);

            TextButton stop = textBtn(Core.bundle.get("musicplayer.stop"), MusicPlayer::stop);
            bottom.add(stop).width(78f).height(BTN_H).pad(2f);

            TextButton add = textBtn(Core.bundle.get("musicplayer.addTrack"), this::showAddDialog);
            bottom.add(add).width(98f).height(BTN_H).pad(2f);

            // 定时停止 / 睡眠定时器按钮（激活时实时显示剩余时间或「本曲后停」）
            TextButton sleepBtn = textBtn(sleepButtonText(), this::sleepTimerDialog);
            final String[] lastSleepTxt = {sleepButtonText()};
            sleepBtn.update(() -> {
                String txt = sleepButtonText();
                if (!lastSleepTxt[0].equals(txt)) {
                    lastSleepTxt[0] = txt;
                    sleepBtn.setText(txt);
                }
                sleepBtn.getLabel().setColor(MusicPlayer.isSleepTimerActive() ? Pal.accent : Color.white);
            });
            bottom.add(sleepBtn).width(92f).height(BTN_H).pad(2f);

            // 联机远端音源控制按钮（独立远端音量 + 屏蔽特定玩家音乐）
            TextButton remoteBtn = textBtn(MusicBar.bundleOr("musicplayer.remoteAudio", "Remote Audio"), this::remoteAudioDialog);
            remoteBtn.update(() -> {
                boolean active = !MusicPlayer.mutedOwners().isEmpty()
                        || Math.abs(MusicPlayer.remoteVolume() - 1f) > 0.01f;
                remoteBtn.getLabel().setColor(active ? Pal.accent : Color.white);
            });
            bottom.add(remoteBtn).width(96f).height(BTN_H).pad(2f);
        }
        ScrollPane bottomScroll = new ScrollPane(bottom, Styles.defaultPane);
        bottomScroll.setScrollingDisabled(false, true);
        bottomScroll.setFadeScrollBars(true);
        cont.add(bottomScroll).growX().height(BTN_H + 8f).padTop(2f).row();

        // —— 更多设置：播放选项勾选 + 缓存空间管理 + 悬浮条复位 ——
        cont.table(more -> {
            more.background(Styles.grayPanel);
            more.margin(4f, 8f, 4f, 8f);
            more.defaults().pad(2f).left();

            // 第 1 行：核心总开关与联机分享（控制行宽，防止撑爆弹窗）
            Table row1 = new Table();
            row1.left();
            row1.defaults().left().padRight(14f);
            {
                CheckBox enable = new CheckBox(Core.bundle.get("musicplayer.enable"));
                final boolean[] syncingEnable = {false};
                enable.setChecked(MusicPlayer.isEnabled());
                enable.update(() -> {
                    boolean want = MusicPlayer.isEnabled();
                    if (enable.isChecked() != want) {
                        syncingEnable[0] = true;
                        enable.setChecked(want);
                        syncingEnable[0] = false;
                    }
                });
                enable.changed(() -> {
                    if (!syncingEnable[0]) MusicPlayer.setEnabled(enable.isChecked());
                });
                enable.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(Core.bundle.get("musicplayer.enableHint"))));
                row1.add(enable);

                CheckBox share = new CheckBox(Core.bundle.get("musicplayer.share"));
                final boolean[] syncingShare = {false};
                share.setChecked(MusicPlayer.isShareEnabled());
                share.update(() -> {
                    boolean want = MusicPlayer.isShareEnabled();
                    if (share.isChecked() != want) {
                        syncingShare[0] = true;
                        share.setChecked(want);
                        syncingShare[0] = false;
                    }
                });
                share.changed(() -> {
                    if (!syncingShare[0]) MusicPlayer.setShareEnabled(share.isChecked());
                });
                share.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(Core.bundle.get("musicplayer.shareHint"))));
                row1.add(share);
            }
            ScrollPane row1Scroll = new ScrollPane(row1, Styles.defaultPane);
            row1Scroll.setScrollingDisabled(false, true);
            row1Scroll.setFadeScrollBars(true);
            more.add(row1Scroll).growX().height(30f).row();

            // 第 2 行：增强播放开关（避让原版 BGM / 淡入淡出 / 记忆断点 / 同步歌词 / 快捷键；窄屏横向可滚）
            Table row2 = new Table();
            row2.left();
            row2.defaults().left().padRight(10f);
            {
                CheckBox duck = new CheckBox(MusicBar.bundleOr("musicplayer.duckBgm", "Duck Vanilla BGM"));
                final boolean[] syncingDuck = {false};
                duck.setChecked(MusicPlayer.isDuckNativeBgm());
                duck.update(() -> {
                    boolean want = MusicPlayer.isDuckNativeBgm();
                    if (duck.isChecked() != want) {
                        syncingDuck[0] = true;
                        duck.setChecked(want);
                        syncingDuck[0] = false;
                    }
                });
                duck.changed(() -> {
                    if (!syncingDuck[0]) MusicPlayer.setDuckNativeBgm(duck.isChecked());
                });
                duck.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(
                        MusicBar.bundleOr("musicplayer.duckBgmHint", "Automatically silence vanilla game BGM while playing"))));
                row2.add(duck);

                CheckBox fade = new CheckBox(MusicBar.bundleOr("musicplayer.fadeToggle", "Fade In/Out"));
                final boolean[] syncingFade = {false};
                fade.setChecked(MusicPlayer.isFadeEnabled());
                fade.update(() -> {
                    boolean want = MusicPlayer.isFadeEnabled();
                    if (fade.isChecked() != want) {
                        syncingFade[0] = true;
                        fade.setChecked(want);
                        syncingFade[0] = false;
                    }
                });
                fade.changed(() -> {
                    if (!syncingFade[0]) MusicPlayer.setFadeEnabled(fade.isChecked());
                });
                row2.add(fade);

                CheckBox resumePos = new CheckBox(MusicBar.bundleOr("musicplayer.resumePosToggle", "Resume Pos"));
                final boolean[] syncingRes = {false};
                resumePos.setChecked(MusicPlayer.isResumePositionEnabled());
                resumePos.update(() -> {
                    boolean want = MusicPlayer.isResumePositionEnabled();
                    if (resumePos.isChecked() != want) {
                        syncingRes[0] = true;
                        resumePos.setChecked(want);
                        syncingRes[0] = false;
                    }
                });
                resumePos.changed(() -> {
                    if (!syncingRes[0]) MusicPlayer.setResumePositionEnabled(resumePos.isChecked());
                });
                row2.add(resumePos);

                CheckBox lyricsCb = new CheckBox(MusicBar.bundleOr("musicplayer.lyricsToggle", "LRC Lyrics"));
                final boolean[] syncingLrc = {false};
                lyricsCb.setChecked(MusicPlayer.isLyricsEnabled());
                lyricsCb.update(() -> {
                    boolean want = MusicPlayer.isLyricsEnabled();
                    if (lyricsCb.isChecked() != want) {
                        syncingLrc[0] = true;
                        lyricsCb.setChecked(want);
                        syncingLrc[0] = false;
                    }
                });
                lyricsCb.changed(() -> {
                    if (!syncingLrc[0]) MusicPlayer.setLyricsEnabled(lyricsCb.isChecked());
                });
                row2.add(lyricsCb);

                CheckBox hotkeysCb = new CheckBox(MusicBar.bundleOr("musicplayer.hotkeysToggle", "Hotkeys"));
                final boolean[] syncingHk = {false};
                hotkeysCb.setChecked(MusicPlayer.isHotkeysEnabled());
                hotkeysCb.update(() -> {
                    boolean want = MusicPlayer.isHotkeysEnabled();
                    if (hotkeysCb.isChecked() != want) {
                        syncingHk[0] = true;
                        hotkeysCb.setChecked(want);
                        syncingHk[0] = false;
                    }
                });
                hotkeysCb.changed(() -> {
                    if (!syncingHk[0]) MusicPlayer.setHotkeysEnabled(hotkeysCb.isChecked());
                });
                hotkeysCb.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(
                        MusicBar.bundleOr("musicplayer.hotkeysHint",
                                "F8 / Ctrl+Alt+Space: Play/Pause | Ctrl+Alt+Left/Right: Prev/Next | Ctrl+Alt+M: Mute | Ctrl+Alt+Up/Down: Vol"))));
                row2.add(hotkeysCb);
            }
            ScrollPane row2Scroll = new ScrollPane(row2, Styles.defaultPane);
            row2Scroll.setScrollingDisabled(false, true);
            row2Scroll.setFadeScrollBars(true);
            more.add(row2Scroll).growX().height(30f).row();

            more.table(row -> {
                final arc.scene.ui.Label cacheLbl = new arc.scene.ui.Label("", Styles.defaultLabel);
                cacheLbl.setColor(Color.lightGray);
                cacheLbl.setFontScale(0.88f);
                cacheLbl.setWrap(false);
                cacheLbl.setEllipsis(true);
                Runnable refreshCacheLbl = () -> {
                    MusicPlayer.CacheStats st = MusicPlayer.cacheStats();
                    cacheLbl.setText(bundleFormat("musicplayer.cacheInfo",
                            "Cache: {0} files ({1})", st.fileCount, LocalAudioFiles.formatFileSize(st.totalBytes)));
                };
                refreshCacheLbl.run();
                row.add(cacheLbl).growX().minWidth(0f).left().padRight(6f);
                row.add(textBtn(MusicBar.bundleOr("musicplayer.clearCache", "Clear Cache"),
                        () -> clearCacheConfirm(refreshCacheLbl))).height(BTN_H).width(114f).padRight(4f);
                TextButton reset = textBtn(Core.bundle.get("musicplayer.resetPos"), () -> MusicBar.resetPosition());
                row.add(reset).height(BTN_H).width(126f).right();
            }).growX().row();
        }).growX().padTop(2f).row();

        // —— 曲目列表（置于底部并 growY 填满剩余高度，消除设置界面下方空白） ——
        trackTable = new Table();
        trackTable.top();
        trackTable.defaults().fillX().padBottom(2f);
        countLbl = new arc.scene.ui.Label("", Styles.outlineLabel);
        countLbl.setColor(Color.lightGray);
        lastCountTotal = -1;

        cont.table(s -> {
            TextField search = new TextField(filterText);
            search.setMessageText(MusicBar.bundleOr("musicplayer.search", "Search tracks"));
            ImageButton clearBtn = tintedIconBtn(Icon.cancel, Color.lightGray, Color.darkGray, 14f);
            clearBtn.visible = filterText != null && !filterText.isEmpty();
            clearBtn.clicked(() -> {
                filterText = "";
                search.setText("");
                clearBtn.visible = false;
                rebuildRows();
            });
            search.changed(() -> {
                filterText = search.getText();
                clearBtn.visible = !filterText.isEmpty();
                rebuildRows();
            });
            s.image(Icon.zoom).size(14f).padRight(4f);
            s.add(search).growX().minWidth(80f).height(32f);
            s.add(clearBtn).size(28f).padLeft(4f);

            // 排序切换按钮
            final TextButton sortBtn = textBtn(sortButtonLabel(), null);
            sortBtn.clicked(() -> {
                sortMode = (sortMode + 1) % MusicLibraryUtils.SORT_COUNT;
                sortBtn.setText(sortButtonLabel());
                sortBtn.setColor(sortMode == MusicLibraryUtils.SORT_DEFAULT ? Color.white : Pal.accent);
                rebuildRows();
            });
            sortBtn.setColor(sortMode == MusicLibraryUtils.SORT_DEFAULT ? Color.white : Pal.accent);
            sortBtn.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(
                    MusicBar.bundleOr("musicplayer.tipSort", "Click to cycle sort order"))));
            s.add(sortBtn).width(102f).height(32f).padLeft(4f);

            // 来源/状态筛选切换按钮
            final TextButton filterBtn = textBtn(filterButtonLabel(), null);
            filterBtn.clicked(() -> {
                filterMode = (filterMode + 1) % MusicLibraryUtils.FILTER_COUNT;
                filterBtn.setText(filterButtonLabel());
                filterBtn.setColor(filterMode == MusicLibraryUtils.FILTER_ALL ? Color.white : Pal.accent);
                rebuildRows();
            });
            filterBtn.setColor(filterMode == MusicLibraryUtils.FILTER_ALL ? Color.white : Pal.accent);
            filterBtn.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).add(
                    MusicBar.bundleOr("musicplayer.tipFilter", "Click to filter by source or availability"))));
            s.add(filterBtn).width(92f).height(32f).padLeft(4f);
        }).growX().padTop(4f).padBottom(2f).row();
        cont.table(h -> {
            h.image(Icon.book).size(12f).padRight(4f);
            h.add(countLbl).left();
            h.addListener(new Tooltip(t -> t.background(Styles.black6).margin(4f).label(
                    () -> bundleFormat("musicplayer.totalCount", "{0} tracks total", MusicPlayer.tracks().size))));
        }).left().padBottom(2f).row();
        // —— 多选批量操作条宿主（仅 multiSelectMode 开启时填充横向可滚栏） ——
        batchBarHost = new Table();
        rebuildBatchBar();
        cont.add(batchBarHost).growX().padBottom(2f).row();
        countLbl.update(() -> {
            int curTotal = MusicPlayer.tracks().size;
            int curIdx = MusicPlayer.currentIndex();
            int curPl = MusicPlayer.playlist().size;
            int curFav = MusicPlayer.favorites().size;
            int curRec = MusicPlayer.recentTracks().size;
            int curRecv = MusicNetwork.receivedAlbumCount();
            if (curRecv != lastReceivedAlbums) {
                lastReceivedAlbums = curRecv;
                rebuildScopeActionBar();
            }
            if (curTotal != lastCountTotal || curIdx != lastCurrentIndex
                    || curPl != lastPlaylistSize || curFav != lastFavSize || curRec != lastRecentSize) {
                lastPlaylistSize = curPl;
                lastFavSize = curFav;
                lastRecentSize = curRec;
                rebuildRows();
            }
        });
        rebuildRows();
        ScrollPane pane = new ScrollPane(trackTable, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        // 曲目列表吃满剩余高度 → 弹窗一直撑到接近屏幕底部（用户要求）。
        // 关键：**全程用像素算**，最后再换算成 cell 单位——因为 Cell.height(x) 内部还会乘一次 Scl.scl()，
        // 混用单位会把列表设成远大于屏幕的高度（实测：弹窗比屏幕还高、看起来"更高了却仍没到底"）。
        // 可用高度 = 屏幕高 - 其它行实际占用 - 上下留白；其它行的实际高度不受列表高度影响，所以这个反推是稳的。
        final float[] listPx = {Math.max(210f, Core.graphics.getHeight() * 0.30f)};
        final arc.scene.ui.layout.Cell<?> paneCell = cont.add(pane).growX()
                .height(listPx[0] / Scl.scl(1f)).padTop(2f);
        paneCell.row();
        update(() -> {
            try {
                if (cont.getHeight() <= 0f || pane.getHeight() <= 0f) return; // 首帧还没布局
                float screenPx = Core.graphics.getHeight();
                float otherPx = 0f;
                for (arc.scene.Element e : cont.getChildren()) {
                    if (e == pane) continue;
                    otherPx += e.getHeight();
                }
                if (otherPx < 100f) return; // 各行为 0：还没完成首次布局，别套用错误值
                float overhead = Math.max(0f, getHeight() - cont.getHeight());
                float oneRowPx = 44f * Scl.scl(1f);
                float safePx = 180f;
                float avail = screenPx - overhead - otherPx - safePx - oneRowPx;
                float targetPx = Math.max(210f, avail);
                if (Math.abs(targetPx - listPx[0]) > 6f) { // 变化不大就不动，避免每帧重排
                    if (MusicBar.debugLogEnabled()) {
                        StringBuilder rows = new StringBuilder();
                        for (arc.scene.Element e : cont.getChildren()) {
                            if (e == pane) continue;
                            rows.append(' ').append(e.getClass().getSimpleName()).append('=').append((int) e.getHeight());
                        }
                        MusicBar.diag("list height: screen=" + (int) screenPx + " contH=" + (int) cont.getHeight()
                                + " overhead=" + (int) overhead + " other=" + (int) otherPx
                                + " -> target=" + (int) targetPx + " (cell=" + (int) (targetPx / Scl.scl(1f)) + ")"
                                + " rows:" + rows);
                    }
                    listPx[0] = targetPx;
                    paneCell.height(targetPx / Scl.scl(1f));
                    cont.invalidateHierarchy();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private String nowPlayingLabel() {
        MusicTrack t = MusicPlayer.currentTrack();
        if (t == null) {
            return MusicBar.bundleOr("musicplayer.none", "(none)");
        }
        return MusicBar.escapeMarkup(t.name);
    }

    /** 秒 → m:ss 格式 */
    private static String formatTime(float sec, float len) {
        return fmt(sec) + " / " + (len > 0f ? fmt(len) : "--:--");
    }

    private static String fmt(float sec) {
        if (Float.isNaN(sec) || Float.isInfinite(sec) || sec < 0f) sec = 0f;
        int total = (int) sec;
        return (total / 60) + ":" + (total % 60 < 10 ? "0" : "") + (total % 60);
    }

    private static String fmt1(float sec) {
        if (Float.isNaN(sec) || Float.isInfinite(sec) || sec < 0f) sec = 0f;
        int m = (int) (sec / 60);
        float s = sec % 60f;
        return m + ":" + (s < 10f ? "0" : "") + String.format(java.util.Locale.US, "%.1f", s);
    }

    /** A-B 区间状态文字：未设置显示「未设置」；两点已设但间距未达 hasAb 阈值时显示「过短未生效」；正常显示区间与开关态（带1位小数便于精确区分，缺键回退） */
    private static String abStatusText() {
        try {
            if (MusicPlayer.hasAb()) {
                float lo = Math.min(MusicPlayer.abA(), MusicPlayer.abB());
                float hi = Math.max(MusicPlayer.abA(), MusicPlayer.abB());
                String on = Core.bundle.get("musicplayer.abOn");
                return (on.contains("??") ? "A-B" : on) + "  " + fmt1(lo) + " - " + fmt1(hi);
            }
            if (MusicPlayer.abA() >= 0f && MusicPlayer.abB() >= 0f) {
                String s = Core.bundle.get("musicplayer.abTooShort");
                return s.contains("??") ? "too short" : s;
            }
            String u = Core.bundle.get("musicplayer.abUnset");
            return u.contains("??") ? "unset" : u;
        } catch (Exception e) { return MusicPlayer.hasAb() ? "A-B" : "unset"; }
    }

    // 倍速对数映射（1/16–16x）：speed = (1/16) * 256^cursor，256 = 16/(1/16)
    private static final float LOG_MIN = MusicPlayer.MIN_SPEED;
    private static final float LOG_RATIO = 16f / MusicPlayer.MIN_SPEED;

    private static float speedToCursor(float speed) {
        speed = Math.max(LOG_MIN, Math.min(16f, speed));
        return (float) (Math.log(speed / LOG_MIN) / Math.log(LOG_RATIO));
    }

    private static float cursorToSpeed(float cursor) {
        cursor = Math.max(0f, Math.min(1f, cursor));
        return (float) (LOG_MIN * Math.pow(LOG_RATIO, cursor));
    }

    private static String formatSpeed(float s) {
        if (Math.abs(s - 1f) < 0.001f) return "1x";
        if (Math.abs(s - Math.round(s)) < 0.001f) return Math.round(s) + "x";
        return String.format(java.util.Locale.US, "%.2fx", s);
    }

    private void togglePlay() {
        // 起播阶段（按钮已画成暂停）也走 pause：否则这一下反而又发起一次 resume，与图标语义相反
        if (MusicPlayer.isPlaying() || MusicPlayer.isStarting()) {
            MusicPlayer.pause();
        } else {
            MusicPlayer.resume();
        }
        // 不再 rebuild()：主按钮图标/「现在播放」面板都有每帧 update 同步，
        // 整窗重建既浪费又会造成按钮短暂重排（观感像闪一下）。
    }

    private String playlistTabLabel() {
        int n = MusicPlayer.playlist().size;
        return MusicBar.bundleOr("musicplayer.playlist", "Playlist") + (n > 0 ? " (" + n + ")" : "");
    }

    private String favoritesTabLabel() {
        int n = MusicPlayer.favorites().size;
        return MusicBar.bundleOr("musicplayer.favorites", "Favorites") + (n > 0 ? " (" + n + ")" : "");
    }

    private String recentTabLabel() {
        int n = MusicPlayer.recentTracks().size;
        return MusicBar.bundleOr("musicplayer.recent", "Recent") + (n > 0 ? " (" + n + ")" : "");
    }

    private String sortButtonLabel() {
        return MusicBar.bundleOr("musicplayer.sort." + sortMode, "Sort");
    }

    private String filterButtonLabel() {
        return MusicBar.bundleOr("musicplayer.filter." + filterMode, "All");
    }

    private static String sleepButtonText() {
        if (MusicPlayer.isStopAfterCurrent()) {
            return MusicBar.bundleOr("musicplayer.sleepAfterCurShort", "End Cur");
        }
        long rem = MusicPlayer.sleepTimerRemainingMs();
        if (rem > 0L) {
            return MusicLibraryUtils.formatRemainingTime(rem);
        }
        return MusicBar.bundleOr("musicplayer.sleepBtn", "Timer");
    }

    /** 根据当前视图（全部曲目 / 播放列表 / 收藏 / 最近 / 自定义专辑）重建上下文操作栏 */
    private void rebuildScopeActionBar() {
        if (scopeActionBar == null) return;
        scopeActionBar.clearChildren();
        scopeActionBar.left();
        scopeActionBar.defaults().height(BTN_H).pad(2f);

        if (isViewingPlaylist()) {
            // 播放列表视图：多选加入 / 播放此列表 / 清空
            scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.multiAddToPlaylist", "Multi-Add"),
                    this::playlistPickTracksDialog)).padRight(2f);
            scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.playPlaylist", "Play List"), () -> {
                if (MusicPlayer.playlist().size == 0) {
                    showToast(MusicBar.bundleOr("musicplayer.playlistEmpty", "Playlist is empty"));
                    return;
                }
                if (!MusicPlayer.activatePlaylist(true)) {
                    showToast(MusicBar.bundleOr("musicplayer.playlistNoPlayable", "No playable tracks in playlist"));
                }
                rebuildRows();
            })).padRight(2f);
            TextButton clearBtn = textBtn(MusicBar.bundleOr("musicplayer.clearPlaylist", "Clear"), this::clearPlaylistConfirm);
            clearBtn.update(() -> clearBtn.setDisabled(MusicPlayer.playlist().size == 0));
            scopeActionBar.add(clearBtn).padRight(6f);
        } else if (isViewingFavorites()) {
            // 收藏视图：一键加入播放列表 / 多选
            TextButton oneClickFav = textBtn(MusicBar.bundleOr("musicplayer.addFavoritesToPlaylist", "Queue Favorites"), () -> {
                MusicPlayer.EnqueueResult res = MusicPlayer.addFavoritesToPlaylist(true);
                showEnqueueToast(res);
                rebuildScopeActionBar();
                rebuildRows();
            });
            oneClickFav.setColor(Pal.accent);
            scopeActionBar.add(oneClickFav).padRight(2f);
            TextButton msBtn = textBtn(MusicBar.bundleOr("musicplayer.multiSelect", "Multi-Select"), () -> {
                multiSelectMode = !multiSelectMode;
                if (!multiSelectMode) multiSelected.clear();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            msBtn.setColor(multiSelectMode ? Pal.accent : Color.white);
            scopeActionBar.add(msBtn).padRight(6f);
        } else if (isViewingRecent()) {
            // 最近播放视图：一键加入播放列表 / 清空历史 / 多选
            TextButton oneClickRec = textBtn(MusicBar.bundleOr("musicplayer.addRecentToPlaylist", "Queue Recent"), () -> {
                MusicPlayer.EnqueueResult res = MusicPlayer.addRecentToPlaylist(true);
                showEnqueueToast(res);
                rebuildScopeActionBar();
                rebuildRows();
            });
            oneClickRec.setColor(Pal.accent);
            scopeActionBar.add(oneClickRec).padRight(2f);
            TextButton clrRec = textBtn(MusicBar.bundleOr("musicplayer.clearRecent", "Clear History"), () -> {
                MusicPlayer.clearRecentTracks();
                rebuildRows();
            });
            clrRec.update(() -> clrRec.setDisabled(MusicPlayer.recentTracks().size == 0));
            scopeActionBar.add(clrRec).padRight(2f);
            TextButton msBtn = textBtn(MusicBar.bundleOr("musicplayer.multiSelect", "Multi-Select"), () -> {
                multiSelectMode = !multiSelectMode;
                if (!multiSelectMode) multiSelected.clear();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            msBtn.setColor(multiSelectMode ? Pal.accent : Color.white);
            scopeActionBar.add(msBtn).padRight(6f);
        } else if (isViewingCustomAlbum()) {
            // 自定义专辑视图：一键加入播放列表 / 管理曲目 / 重命名 / 分享专辑 / 多选 / 删除专辑
            TextButton oneClickBtn = textBtn(MusicBar.bundleOr("musicplayer.addAlbumToPlaylist", "Add Album to Playlist"),
                    this::enqueueCurrentAlbumToPlaylist);
            oneClickBtn.setColor(Pal.accent);
            scopeActionBar.add(oneClickBtn).padRight(2f);
            scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.manageTracks", "Tracks"),
                    () -> albumPickTracksDialog(filterAlbum))).padRight(2f);
            scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.renameAlbum", "Rename"),
                    () -> renameAlbumDialog(filterAlbum))).padRight(2f);
            scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.shareAlbum", "Share"),
                    () -> shareAlbumDialog(filterAlbum))).padRight(2f);
            TextButton msBtn = textBtn(MusicBar.bundleOr("musicplayer.multiSelect", "Multi-Select"), () -> {
                multiSelectMode = !multiSelectMode;
                if (!multiSelectMode) multiSelected.clear();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            msBtn.setColor(multiSelectMode ? Pal.accent : Color.white);
            scopeActionBar.add(msBtn).padRight(2f);
            TextButton delBtn = textBtn(MusicBar.bundleOr("musicplayer.deleteAlbum", "Delete Album"),
                    this::deleteCurrentAlbum);
            scopeActionBar.add(delBtn).padRight(6f);
        } else {
            // 全部曲目视图：多选加入播放列表
            TextButton msBtn = textBtn(MusicBar.bundleOr("musicplayer.multiSelectToPlaylist", "Multi-Select"), () -> {
                multiSelectMode = !multiSelectMode;
                if (!multiSelectMode) multiSelected.clear();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            msBtn.setColor(multiSelectMode ? Pal.accent : Color.white);
            scopeActionBar.add(msBtn).padRight(6f);
        }

        // 右侧全局常驻入口：新建专辑 + 导入分享（含收到的联机分享角标）
        scopeActionBar.add(textBtn(MusicBar.bundleOr("musicplayer.newAlbum", "New Album"),
                this::newAlbumDialog)).padRight(2f);
        int recvCount = MusicNetwork.receivedAlbumCount();
        lastReceivedAlbums = recvCount;
        String importLabel = recvCount > 0
                ? bundleFormat("musicplayer.receivedSharesBtn", "Shared ({0})", recvCount)
                : MusicBar.bundleOr("musicplayer.importShared", "Import Share");
        TextButton importBtn = textBtn(importLabel, this::importSharedAlbumDialog);
        if (recvCount > 0) importBtn.setColor(Pal.accent);
        scopeActionBar.add(importBtn);
    }

    /** 重建多选批量操作栏（非多选态保持 0 高度不占空间；多选态内置横向滚动防窄屏溢出） */
    private void rebuildBatchBar() {
        if (batchBarHost == null) return;
        batchBarHost.clearChildren();
        if (!multiSelectMode || isViewingPlaylist()) return;
        Table batchBar = new Table();
        batchBar.left();
        batchBar.background(Styles.grayPanelDark);
        batchBar.margin(4f, 6f, 4f, 6f);
        batchBar.defaults().height(BTN_H - 2f).pad(2f);

        arc.scene.ui.Label selLbl = new arc.scene.ui.Label(
                bundleFormat("musicplayer.selectedCount", "Selected: {0}", multiSelected.size()),
                Styles.outlineLabel);
        selLbl.setColor(Pal.accent);
        batchBar.add(selLbl).left().padRight(6f);

        batchBar.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
            for (int i = 0; i < visibleSelectableHashes.size; i++) {
                multiSelected.add(visibleSelectableHashes.get(i));
            }
            rebuildBatchBar();
            rebuildRows();
        }));
        batchBar.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
            multiSelected.clear();
            rebuildBatchBar();
            rebuildRows();
        }));
        TextButton toPl = textBtn(MusicBar.bundleOr("musicplayer.addSelectedToPlaylist", "Add to Playlist"), () -> {
            if (multiSelected.isEmpty()) {
                showToast(MusicBar.bundleOr("musicplayer.selectAtLeastOne", "Select at least one track"));
                return;
            }
            MusicPlayer.EnqueueResult res = MusicPlayer.addToPlaylist(multiSelected);
            if (res.added > 0 || res.alreadyInPlaylist > 0) {
                MusicPlayer.activatePlaylist(true);
            }
            showEnqueueToast(res);
            exitMultiSelect();
            rebuildScopeActionBar();
            rebuildBatchBar();
            rebuildRows();
        });
        toPl.setColor(Pal.accent);
        batchBar.add(toPl);

        batchBar.add(textBtn(MusicBar.bundleOr("musicplayer.addSelectedToAlbum", "Add to Album"), () -> {
            if (multiSelected.isEmpty()) {
                showToast(MusicBar.bundleOr("musicplayer.selectAtLeastOne", "Select at least one track"));
                return;
            }
            batchAddToAlbumDialog();
        }));

        batchBar.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), () -> {
            exitMultiSelect();
            rebuildScopeActionBar();
            rebuildBatchBar();
            rebuildRows();
        }));

        ScrollPane batchScroll = new ScrollPane(batchBar, Styles.defaultPane);
        batchScroll.setScrollingDisabled(false, true);
        batchScroll.setFadeScrollBars(true);
        batchBarHost.add(batchScroll).growX().height(BTN_H + 10f);
    }

    private void showEnqueueToast(MusicPlayer.EnqueueResult res) {
        if (res == null) return;
        if (res.added > 0 && res.missing > 0) {
            showToast(bundleFormat("musicplayer.enqueuePartial",
                    "Added {0} to playlist ({1} missing skipped)", res.added, res.missing));
        } else if (res.added > 0) {
            showToast(bundleFormat("musicplayer.enqueueAdded",
                    "Added {0} to playlist", res.added));
        } else if (res.alreadyInPlaylist > 0) {
            showToast(MusicBar.bundleOr("musicplayer.enqueueAllExists", "All available tracks are already in playlist"));
        } else if (res.missing > 0) {
            showToast(MusicBar.bundleOr("musicplayer.enqueueAllMissing", "All tracks are missing locally"));
        } else {
            showToast(MusicBar.bundleOr("musicplayer.albumEmpty", "No tracks in this album"));
        }
    }

    /** 一键将当前自建专辑中的本地可用曲目按序加入播放列表 */
    private void enqueueCurrentAlbumToPlaylist() {
        if (!isViewingCustomAlbum()) return;
        MusicPlayer.EnqueueResult res = MusicPlayer.addAlbumToPlaylist(filterAlbum, true);
        showEnqueueToast(res);
        rebuildScopeActionBar();
        rebuildRows();
    }

    private void clearPlaylistConfirm() {
        if (MusicPlayer.playlist().size == 0) return;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.clearPlaylist", "Clear Playlist"));
        dlg.cont.add(MusicBar.bundleOr("musicplayer.clearPlaylistConfirm", "Clear all tracks from playlist?")).pad(10f).row();
        dlg.buttons.defaults().height(BTN_H).width(100f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            MusicPlayer.clearPlaylist();
            dlg.hide();
            rebuildScopeActionBar();
            rebuildRows();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    private void updateCountLabel(int visible, int total, boolean filtered) {
        lastCountTotal = MusicPlayer.tracks().size;
        lastPlaylistSize = MusicPlayer.playlist().size;
        lastFavSize = MusicPlayer.favorites().size;
        lastRecentSize = MusicPlayer.recentTracks().size;
        if (countLbl == null) return;
        if (isViewingPlaylist()) {
            countLbl.setText("[gray]" + bundleFormat("musicplayer.playlistCount", "Playlist ({0})", visible) + "[]");
            return;
        }
        if (isViewingFavorites()) {
            countLbl.setText("[gray]" + bundleFormat("musicplayer.favoritesCount", "Favorites ({0})", visible) + "[]");
            return;
        }
        if (isViewingRecent()) {
            countLbl.setText("[gray]" + bundleFormat("musicplayer.recentCount", "Recent ({0})", visible) + "[]");
            return;
        }
        String txt = filtered
                ? "[gray]" + bundleFormat("musicplayer.trackListFiltered", "Tracks ({0}/{1})", visible, total) + "[]"
                : "[gray]" + bundleFormat("musicplayer.trackList", "Tracks ({0})", total) + "[]";
        countLbl.setText(txt);
    }

    private void rebuildRows() {
        if (trackTable == null) return;
        trackTable.clearChildren();
        visibleSelectableHashes.clear();
        Seq<MusicTrack> tracks = MusicPlayer.tracks();
        int total = tracks.size;
        String ft = filterText == null ? "" : filterText.trim().toLowerCase();
        int current = MusicPlayer.currentIndex();
        lastCurrentIndex = current;
        String currentHash = (current >= 0 && current < tracks.size) ? tracks.get(current).cacheHash : null;
        float rowNameMaxPx = Math.max(Scl.scl(120f), Math.min(Scl.scl(340f), Core.graphics.getWidth() * 0.26f));

        // 1) 播放列表视图（按歌单顺序展示，支持上下移与移出播放列表）
        if (isViewingPlaylist()) {
            Seq<String> pl = MusicPlayer.playlist();
            int count = 0;
            for (int pos = 0; pos < pl.size; pos++) {
                final int rowPos = pos;
                final String hash = pl.get(pos);
                MusicTrack t = MusicPlayer.trackByHash(hash);
                if (t == null) continue;
                if (!ft.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(ft))) continue;
                count++;
                boolean available = MusicPlayer.isTrackAvailableLocally(t);
                boolean isCurrent = hash.equals(currentHash);
                Table row = new Table();
                if (isCurrent) row.background(Styles.grayPanel);
                else if (count % 2 == 0) row.background(Styles.grayPanelDark);
                row.defaults().pad(2f);

                arc.scene.ui.Label idxLbl = new arc.scene.ui.Label((pos + 1) + ".", Styles.outlineLabel);
                idxLbl.setColor(isCurrent ? Pal.accent : Color.gray);
                row.add(idxLbl).width(28f).right().padRight(4f);

                String safeName = MusicBar.escapeMarkup(t.name);
                String missingTag = " [gray](" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
                String display = available
                        ? (isCurrent ? "[accent]> " : "") + safeName + (isCurrent ? "[]" : "")
                        : "[gray]" + safeName + "[]" + missingTag;
                MusicBar.MarqueeLabel name = new MusicBar.MarqueeLabel(display, Styles.outlineLabel);
                name.setColor(!available ? Color.gray : (isCurrent ? Pal.accent : Color.white));
                name.maxPref = rowNameMaxPx;
                final String missingName = t.name;
                name.clicked(() -> {
                    if (!MusicPlayer.isTrackAvailableLocally(t)) {
                        showToast(bundleFormat("musicplayer.missingLocalToast", "Missing local audio: {0}", missingName));
                        return;
                    }
                    int curIdx = MusicPlayer.indexOfHash(hash);
                    if (curIdx >= 0) {
                        MusicPlayer.setActiveAlbum(MusicPlayer.PLAYLIST_SCOPE);
                        MusicPlayer.play(curIdx);
                        rebuildRows();
                    }
                });
                row.add(name).height(44f).growX().minWidth(0f).padRight(8f);

                String typeLabel = (t.typeKey != null && !t.typeKey.isEmpty())
                        ? MusicBar.bundleOr(t.typeKey, t.typeKey) : "?";
                row.add("[gray](" + MusicBar.escapeMarkup(typeLabel) + ")[]")
                        .width(80f).right().color(Color.gray);

                arc.scene.ui.Label timeLbl = new arc.scene.ui.Label(available ? trackTimeText(t) : "--:--", Styles.outlineLabel);
                timeLbl.setColor(available ? Color.gray : Color.darkGray);
                row.add(timeLbl).width(56f).right();

                ImageButton upBtn = tintedIconBtn(Icon.up, Color.lightGray, Color.darkGray, 15f);
                upBtn.setDisabled(pos == 0 || !ft.isEmpty());
                upBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.moveUp", "Move Up"))));
                upBtn.clicked(() -> {
                    if (MusicPlayer.movePlaylistItem(rowPos, rowPos - 1)) rebuildRows();
                });
                row.add(upBtn).size(28f).padLeft(2f);

                ImageButton downBtn = tintedIconBtn(Icon.down, Color.lightGray, Color.darkGray, 15f);
                downBtn.setDisabled(pos == pl.size - 1 || !ft.isEmpty());
                downBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.moveDown", "Move Down"))));
                downBtn.clicked(() -> {
                    if (MusicPlayer.movePlaylistItem(rowPos, rowPos + 1)) rebuildRows();
                });
                row.add(downBtn).size(28f);

                ImageButton remBtn = tintedIconBtn(Icon.cancel, Color.lightGray, Color.darkGray, 16f);
                remBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(MusicBar.bundleOr("musicplayer.removeFromPlaylist", "Remove from Playlist"))));
                remBtn.clicked(() -> {
                    MusicPlayer.removeFromPlaylistAt(rowPos);
                    rebuildScopeActionBar();
                    rebuildRows();
                });
                row.add(remBtn).size(32f).padLeft(2f);

                trackTable.add(row).growX().row();
            }
            updateCountLabel(count, pl.size, !ft.isEmpty());
            if (count == 0) {
                String msg = !ft.isEmpty()
                        ? bundleFormat("musicplayer.noMatch", "No match: {0}", MusicBar.escapeMarkup(ft))
                        : MusicBar.bundleOr("musicplayer.playlistEmptyHint", "Playlist is empty. Multi-select tracks or add an album.");
                trackTable.add(msg).color(Color.lightGray).pad(10f);
            }
            return;
        }

        // 2) 收藏视图
        if (isViewingFavorites()) {
            renderHashScopeView(MusicPlayer.favorites(), ft, currentHash, rowNameMaxPx,
                    MusicBar.bundleOr("musicplayer.favoritesEmpty", "No favorite tracks yet. Click the star/save button on any track."));
            return;
        }

        // 3) 最近播放历史视图
        if (isViewingRecent()) {
            renderHashScopeView(MusicPlayer.recentTracks(), ft, currentHash, rowNameMaxPx,
                    MusicBar.bundleOr("musicplayer.recentEmpty", "No recently played tracks yet."));
            return;
        }

        // 4) 自定义专辑视图（支持保留并灰显分享专辑中本地缺失的曲目，自动重匹配新导入/缓存的本地音频）
        if (isViewingCustomAlbum()) {
            MusicPlayer.Album album = MusicPlayer.findAlbum(filterAlbum);
            if (album == null) {
                filterAlbum = null;
                rebuildScopeActionBar();
            } else {
                MusicPlayer.reconcileAlbumRefs(album);
                if (album.sharedBy != null && !album.sharedBy.isEmpty()) {
                    arc.scene.ui.Label sharedLbl = new arc.scene.ui.Label(
                            bundleFormat("musicplayer.sharedFromBanner", "Shared by {0}", MusicBar.escapeMarkup(album.sharedBy)),
                            Styles.defaultLabel);
                    sharedLbl.setColor(Color.lightGray);
                    trackTable.add(sharedLbl).left().pad(4f, 6f, 4f, 6f).row();
                }
                java.util.List<MusicLibraryUtils.TrackMeta> metas = new java.util.ArrayList<>();
                for (int i = 0; i < album.hashes.size; i++) {
                    String hash = album.hashes.get(i);
                    MusicTrack t = MusicPlayer.trackByHash(hash);
                    if (t != null) {
                        boolean avail = MusicPlayer.isTrackAvailableLocally(t);
                        if (!MusicLibraryUtils.matchesFilter(t.type, avail, filterMode)) continue;
                        if (!ft.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(ft))) continue;
                        metas.add(new MusicLibraryUtils.TrackMeta(i, t.name,
                                MusicPlayer.trackLengthCached(t), MusicPlayer.trackSizeCached(t)));
                    } else {
                        MusicAlbumShare.TrackRef ref = album.findRef(hash);
                        int refType = ref != null ? ref.type : MusicTrack.LOCAL;
                        if (!MusicLibraryUtils.matchesFilter(refType, false, filterMode)) continue;
                        String rawName = (ref != null && ref.name != null && !ref.name.isEmpty()) ? ref.name : hash;
                        if (!ft.isEmpty() && !rawName.toLowerCase().contains(ft)) continue;
                        metas.add(new MusicLibraryUtils.TrackMeta(i, rawName, -1f, -1L));
                    }
                }
                java.util.List<Integer> order = MusicLibraryUtils.sortIndices(metas, sortMode);
                int count = 0;
                int missingCount = 0;
                for (int idx : order) {
                    final String hash = album.hashes.get(idx);
                    MusicTrack t = MusicPlayer.trackByHash(hash);
                    count++;
                    if (t != null) {
                        boolean available = MusicPlayer.isTrackAvailableLocally(t);
                        if (!available) missingCount++;
                        addLibraryTrackRow(t, hash, available, hash.equals(currentHash), count, rowNameMaxPx, true);
                    } else {
                        MusicAlbumShare.TrackRef ref = album.findRef(hash);
                        String rawName = (ref != null && ref.name != null && !ref.name.isEmpty()) ? ref.name : hash;
                        missingCount++;
                        addMissingAlbumRefRow(album.name, hash, ref, rawName, count, rowNameMaxPx);
                    }
                }
                updateCountLabel(count, album.hashes.size,
                        !ft.isEmpty() || filterMode != MusicLibraryUtils.FILTER_ALL || missingCount > 0);
                if (count == 0) {
                    String msg = (!ft.isEmpty() || filterMode != MusicLibraryUtils.FILTER_ALL)
                            ? bundleFormat("musicplayer.noMatch", "No match: {0}", MusicBar.escapeMarkup(ft.isEmpty() ? filterButtonLabel() : ft))
                            : Core.bundle.get("musicplayer.albumEmpty");
                    trackTable.add(msg).color(Color.lightGray).pad(10f);
                }
                return;
            }
        }

        // 5) 全部曲目视图（支持搜索、类型/状态筛选与多维度排序）
        boolean filtered = !ft.isEmpty() || filterMode != MusicLibraryUtils.FILTER_ALL;
        if (total == 0) {
            updateCountLabel(0, 0, filtered);
            trackTable.add(Core.bundle.get("musicplayer.empty")).color(Color.lightGray).pad(10f);
            return;
        }
        java.util.List<MusicLibraryUtils.TrackMeta> metas = new java.util.ArrayList<>();
        for (int i = 0; i < tracks.size; i++) {
            MusicTrack t = tracks.get(i);
            boolean available = MusicPlayer.isTrackAvailableLocally(t);
            if (!MusicLibraryUtils.matchesFilter(t.type, available, filterMode)) continue;
            if (!ft.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(ft))) continue;
            metas.add(new MusicLibraryUtils.TrackMeta(i, t.name,
                    MusicPlayer.trackLengthCached(t), MusicPlayer.trackSizeCached(t)));
        }
        java.util.List<Integer> order = MusicLibraryUtils.sortIndices(metas, sortMode);
        int count = 0;
        for (int idx : order) {
            MusicTrack t = tracks.get(idx);
            count++;
            boolean available = MusicPlayer.isTrackAvailableLocally(t);
            addLibraryTrackRow(t, t.cacheHash, available, current == idx, count, rowNameMaxPx, false);
        }
        updateCountLabel(count, total, filtered);
        if (count == 0) {
            String msg = filtered
                    ? bundleFormat("musicplayer.noMatch", "No match: {0}", MusicBar.escapeMarkup(ft.isEmpty() ? filterButtonLabel() : ft))
                    : Core.bundle.get("musicplayer.albumEmpty");
            trackTable.add(msg).color(Color.lightGray).pad(10f);
        }
    }

    /** 渲染基于 hash 列表的特殊视图（收藏 / 最近播放），支持搜索、筛选与排序 */
    private void renderHashScopeView(Seq<String> hashes, String ft, String currentHash, float rowNameMaxPx, String emptyText) {
        java.util.List<MusicLibraryUtils.TrackMeta> metas = new java.util.ArrayList<>();
        for (int i = 0; i < hashes.size; i++) {
            String h = hashes.get(i);
            MusicTrack t = MusicPlayer.trackByHash(h);
            if (t == null) continue;
            boolean available = MusicPlayer.isTrackAvailableLocally(t);
            if (!MusicLibraryUtils.matchesFilter(t.type, available, filterMode)) continue;
            if (!ft.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(ft))) continue;
            metas.add(new MusicLibraryUtils.TrackMeta(i, t.name,
                    MusicPlayer.trackLengthCached(t), MusicPlayer.trackSizeCached(t)));
        }
        java.util.List<Integer> order = MusicLibraryUtils.sortIndices(metas, sortMode);
        int count = 0;
        for (int idx : order) {
            String h = hashes.get(idx);
            MusicTrack t = MusicPlayer.trackByHash(h);
            if (t == null) continue;
            count++;
            boolean available = MusicPlayer.isTrackAvailableLocally(t);
            addLibraryTrackRow(t, h, available, h.equals(currentHash), count, rowNameMaxPx, true);
        }
        boolean filtered = !ft.isEmpty() || filterMode != MusicLibraryUtils.FILTER_ALL;
        updateCountLabel(count, hashes.size, filtered);
        if (count == 0) {
            String msg = filtered
                    ? bundleFormat("musicplayer.noMatch", "No match: {0}", MusicBar.escapeMarkup(ft.isEmpty() ? filterButtonLabel() : ft))
                    : emptyText;
            trackTable.add(msg).color(Color.lightGray).pad(10f);
        }
    }

    /** 渲染一条曲库行（全部曲目/收藏/最近/专辑内曲目）；本地缺失时整体灰显并支持一键重新定位 */
    private void addLibraryTrackRow(MusicTrack t, String hash, boolean available, boolean isCurrent,
                                    int rowIndex, float rowNameMaxPx, boolean inScopeView) {
        if (available) visibleSelectableHashes.add(hash);
        boolean fav = MusicPlayer.isFavorite(hash);
        Table row = new Table();
        if (isCurrent && available) row.background(Styles.grayPanel);
        else if (rowIndex % 2 == 0) row.background(Styles.grayPanelDark);
        row.defaults().pad(2f);

        if (multiSelectMode) {
            CheckBox cb = new CheckBox("");
            cb.setChecked(available && multiSelected.contains(hash));
            cb.setDisabled(!available);
            if (!available) cb.setColor(Color.gray);
            cb.changed(() -> {
                if (!available) {
                    cb.setChecked(false);
                    return;
                }
                if (cb.isChecked()) multiSelected.add(hash);
                else multiSelected.remove(hash);
                rebuildBatchBar();
            });
            row.add(cb).size(30f).padRight(2f);
        }

        String safeName = MusicBar.escapeMarkup(t.name);
        String favBadge = fav ? "[accent]* []" : "";
        String displayName;
        if (!available) {
            displayName = "[gray]" + safeName + " (" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
        } else {
            displayName = (isCurrent ? "[accent]> " : "") + favBadge + safeName + (isCurrent ? "[]" : "");
        }
        MusicBar.MarqueeLabel name = new MusicBar.MarqueeLabel(displayName, Styles.outlineLabel);
        name.setColor(!available ? Color.gray : (isCurrent ? Pal.accent : Color.white));
        name.maxPref = rowNameMaxPx;
        name.clicked(() -> {
            if (multiSelectMode) {
                if (!available) {
                    showToast(bundleFormat("musicplayer.missingLocalToast", "Missing local audio: {0}", t.name));
                    return;
                }
                if (multiSelected.contains(hash)) multiSelected.remove(hash);
                else multiSelected.add(hash);
                rebuildBatchBar();
                rebuildRows();
                return;
            }
            if (!MusicPlayer.isTrackAvailableLocally(t)) {
                showToast(bundleFormat("musicplayer.missingLocalToast", "Missing local audio: {0}", t.name));
                return;
            }
            int curIdx = MusicPlayer.indexOfHash(hash);
            if (curIdx >= 0) {
                if (inScopeView && filterAlbum != null) {
                    MusicPlayer.setActiveAlbum(filterAlbum);
                }
                MusicPlayer.play(curIdx);
                rebuildRows();
            }
        });
        row.add(name).height(44f).growX().minWidth(0f).padRight(6f);

        String typeLabel = (t.typeKey != null && !t.typeKey.isEmpty())
                ? MusicBar.bundleOr(t.typeKey, t.typeKey) : "?";
        row.add("[gray](" + MusicBar.escapeMarkup(typeLabel) + ")[]")
                .width(76f).right().color(Color.gray);

        arc.scene.ui.Label timeLbl = new arc.scene.ui.Label(available ? trackTimeText(t) : "--:--", Styles.outlineLabel);
        timeLbl.setColor(available ? Color.gray : Color.darkGray);
        row.add(timeLbl).width(52f).right();

        arc.scene.ui.Label sizeLbl = new arc.scene.ui.Label(available ? trackSizeText(t) : "--", Styles.outlineLabel);
        sizeLbl.setColor(available ? Color.gray : Color.darkGray);
        row.add(sizeLbl).width(56f).right().padLeft(2f);

        // 1) 下一首播放（插队）或缺失本地曲一键重新定位（独立 style 副本，避免 ImageButton.draw 覆盖颜色）
        if (!available && t.isLocal()) {
            ImageButton relinkBtn = tintedIconBtn(Icon.folder, Pal.accent, Color.darkGray, 15f);
            relinkBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                    MusicBar.bundleOr("musicplayer.relinkLocal", "Relink Local File"))));
            relinkBtn.clicked(() -> localSingleFilePickerDialog(hash, t.name));
            row.add(relinkBtn).size(28f).padLeft(4f);
        } else {
            ImageButton nextBtn = tintedIconBtn(Icon.rightSmall, available ? Color.lightGray : Color.darkGray, Color.darkGray, 15f);
            nextBtn.setDisabled(!available);
            nextBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                    MusicBar.bundleOr("musicplayer.playNext", "Play Next"))));
            nextBtn.clicked(() -> {
                if (!available) return;
                if (MusicPlayer.playNext(hash)) {
                    showToast(bundleFormat("musicplayer.playNextToast", "Queued next: {0}", t.name));
                    rebuildRows();
                }
            });
            row.add(nextBtn).size(28f).padLeft(4f);
        }

        // 2) 快捷加入/移出播放列表按钮
        boolean inPl = MusicPlayer.isInPlaylist(hash);
        ImageButton plToggle = tintedIconBtn(inPl ? Icon.list : Icon.add,
                !available ? Color.darkGray : (inPl ? Pal.accent : Color.lightGray), Color.darkGray, 15f);
        plToggle.setDisabled(!available);
        plToggle.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                inPl ? MusicBar.bundleOr("musicplayer.removeFromPlaylist", "Remove from Playlist")
                     : MusicBar.bundleOr("musicplayer.addToPlaylist", "Add to Playlist"))));
        plToggle.clicked(() -> {
            if (!available) return;
            if (MusicPlayer.isInPlaylist(hash)) {
                MusicPlayer.removeFromPlaylist(hash);
            } else {
                MusicPlayer.addToPlaylist(hash);
            }
            rebuildRows();
        });
        row.add(plToggle).size(28f).padLeft(2f);

        // 3) 收藏 / 取消收藏按钮
        ImageButton favBtn = tintedIconBtn(Icon.save, fav ? Pal.accent : Color.gray, Color.darkGray, 15f);
        favBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                fav ? MusicBar.bundleOr("musicplayer.unfavorite", "Remove Favorite")
                    : MusicBar.bundleOr("musicplayer.favorite", "Add to Favorites"))));
        favBtn.clicked(() -> {
            MusicPlayer.toggleFavorite(hash);
            rebuildRows();
        });
        row.add(favBtn).size(28f).padLeft(2f);

        // 4) 曲目更多操作菜单（重命名 / 专辑归属 / 下一首 / 重新定位 / 删除）
        ImageButton moreBtn = tintedIconBtn(Icon.edit, Color.lightGray, Color.darkGray, 15f);
        moreBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                MusicBar.bundleOr("musicplayer.trackActions", "More Actions"))));
        moreBtn.clicked(() -> trackActionsDialog(hash));
        row.add(moreBtn).size(30f).padLeft(2f);

        trackTable.add(row).growX().row();
    }

    /** 渲染分享专辑中“本地无此音乐”的灰色占位行（点击提示缺少的文件名，支持一键重新定位或从专辑移出） */
    private void addMissingAlbumRefRow(String albumName, String hash, MusicAlbumShare.TrackRef ref,
                                       String rawName, int rowIndex, float rowNameMaxPx) {
        Table row = new Table();
        if (rowIndex % 2 == 0) row.background(Styles.grayPanelDark);
        row.defaults().pad(2f);

        if (multiSelectMode) {
            row.add().size(30f).padRight(2f);
        }

        String safeName = MusicBar.escapeMarkup(rawName);
        MusicBar.MarqueeLabel name = new MusicBar.MarqueeLabel("[gray]" + safeName + "[]", Styles.outlineLabel);
        name.setColor(Color.gray);
        name.maxPref = rowNameMaxPx;
        final String hintFile = (ref != null && ref.fileName != null && !ref.fileName.isEmpty()) ? ref.fileName : rawName;
        name.clicked(() -> showToast(bundleFormat("musicplayer.missingLocalToast", "Missing local audio: {0}", hintFile)));
        row.add(name).height(44f).growX().minWidth(0f).padRight(8f);

        String missingLabel = MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally");
        row.add("[gray](" + MusicBar.escapeMarkup(missingLabel) + ")[]")
                .width(106f).right().color(Color.gray);

        arc.scene.ui.Label timeLbl = new arc.scene.ui.Label("--:--", Styles.outlineLabel);
        timeLbl.setColor(Color.darkGray);
        row.add(timeLbl).width(52f).right();

        arc.scene.ui.Label sizeLbl = new arc.scene.ui.Label("--", Styles.outlineLabel);
        sizeLbl.setColor(Color.darkGray);
        row.add(sizeLbl).width(56f).right().padLeft(2f);

        ImageButton relinkBtn = tintedIconBtn(Icon.folder, Pal.accent, Color.darkGray, 15f);
        relinkBtn.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                MusicBar.bundleOr("musicplayer.relinkLocal", "Relink Local File"))));
        relinkBtn.clicked(() -> localSingleFilePickerDialog(hash, hintFile));
        row.add(relinkBtn).size(28f).padLeft(4f);

        ImageButton rem = tintedIconBtn(Icon.cancel, Color.gray, Color.darkGray, 16f);
        rem.addListener(new Tooltip(tbl -> tbl.background(Styles.black6).margin(4f).add(
                MusicBar.bundleOr("musicplayer.removeFromAlbum", "Remove from Album"))));
        rem.clicked(() -> {
            MusicPlayer.removeTrackHashFromAlbum(albumName, hash);
            rebuildRows();
        });
        row.add(rem).size(30f).padLeft(2f);

        trackTable.add(row).growX().row();
    }

    /** 判断某曲目 hash 是否属于指定专辑 */
    private static boolean isInAlbum(String albumName, String hash) {
        if (albumName == null || MusicPlayer.isSpecialScope(albumName)) return false;
        for (MusicPlayer.Album a : MusicPlayer.albums()) {
            if (albumName.equals(a.name) && a.hashes.contains(hash)) return true;
        }
        return false;
    }

    /**
     * 从曲目列表**多选**加入/移出指定专辑（用户需求：选好专辑后，从音乐播放器列表里挑曲）。
     * 拍快照并按 hash 写回，避免弹窗打开期间曲目增删导致越界或错位。
     */
    private void albumPickTracksDialog(String albumName) {
        if (albumName == null) return;
        final Seq<MusicTrack> snapshot = new Seq<>(MusicPlayer.tracks());

        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.pickTracks"));
        Table list = new Table();
        list.top();
        list.defaults().pad(2f).left();
        final boolean[] checked = new boolean[snapshot.size];
        final Seq<CheckBox> boxes = new Seq<>();
        for (int i = 0; i < snapshot.size; i++) {
            MusicTrack t = snapshot.get(i);
            checked[i] = isInAlbum(albumName, t.cacheHash);
            final int idx = i;
            boolean avail = MusicPlayer.isTrackAvailableLocally(t);
            String label = MusicBar.escapeMarkup(t.name == null ? "?" : t.name);
            if (!avail) {
                label = "[gray]" + label + " (" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
            }
            CheckBox cb = new CheckBox(label);
            if (!avail) cb.setColor(Color.gray);
            cb.setChecked(checked[i]);
            cb.changed(() -> checked[idx] = cb.isChecked());
            boxes.add(cb);
            list.add(cb).growX().row();
        }
        if (snapshot.size == 0) list.add(Core.bundle.get("musicplayer.empty")).color(Color.lightGray).pad(10f);

        dlg.cont.add(Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                + MusicBar.escapeMarkup(albumName) + "[]").pad(8f).row();
        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).growX().height(320f).pad(4f).row();
        dlg.cont.table(row -> {
            row.defaults().height(BTN_H).pad(2f);
            row.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
                for (int i = 0; i < checked.length; i++) { checked[i] = true; boxes.get(i).setChecked(true); }
            })).growX();
            row.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
                for (int i = 0; i < checked.length; i++) { checked[i] = false; boxes.get(i).setChecked(false); }
            })).growX();
        }).growX().padTop(4f).row();
        // 确定：按 hash 差异写回（即使曲目列表在打开期间变动也绝不越界/错位）
        dlg.buttons.defaults().height(BTN_H).width(120f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            for (int i = 0; i < snapshot.size; i++) {
                MusicTrack t = snapshot.get(i);
                boolean was = isInAlbum(albumName, t.cacheHash);
                if (checked[i] && !was) MusicPlayer.addTrackHashToAlbum(albumName, t.cacheHash);
                else if (!checked[i] && was) MusicPlayer.removeTrackHashFromAlbum(albumName, t.cacheHash);
            }
            dlg.hide();
            rebuildRows();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    private void albumAssignDialog(String trackHash) {
        MusicTrack t = MusicPlayer.trackByHash(trackHash);
        if (t == null) return;
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.addToAlbum"));
        Table list = new Table();
        list.top();
        list.add(MusicBar.bundleOr("musicplayer.albumAssigned", "In album") + ": [accent]"
                + MusicBar.escapeMarkup(t.name) + "[]").left().pad(4f).row();
        Seq<MusicPlayer.Album> albums = MusicPlayer.albums();
        if (albums.size == 0) {
            list.add(Core.bundle.get("musicplayer.noAlbum")).color(Color.lightGray).pad(6f).row();
        }
        for (int i = 0; i < albums.size; i++) {
            MusicPlayer.Album a = albums.get(i);
            final String albumName = a.name;
            boolean inAlbum = a.hashes.contains(trackHash);
            String label = (inAlbum ? "[accent]* []" : "  ") + MusicBar.escapeMarkup(a.name);
            TextButton b = textBtn(label, null);
            b.clicked(() -> {
                if (isInAlbum(albumName, trackHash)) MusicPlayer.removeTrackHashFromAlbum(albumName, trackHash);
                else MusicPlayer.addTrackHashToAlbum(albumName, trackHash);
                dlg.hide();
                rebuildRows();
            });
            list.add(b).growX().height(BTN_H).pad(2f).row();
        }
        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        dlg.cont.add(pane).grow().height(220f);
        TextButton ok = textBtn(Core.bundle.get("musicplayer.confirm"), dlg::hide);
        dlg.buttons.add(ok).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 删除当前正在筛选的自定义专辑（带二次确认） */
    private void deleteCurrentAlbum() {
        if (!isViewingCustomAlbum()) return;
        final String targetAlbum = filterAlbum;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.deleteAlbum", "Delete Album"));
        String q = bundleFormat("musicplayer.deleteAlbumConfirm",
                "Delete album \"{0}\"?", MusicBar.escapeMarkup(targetAlbum));
        dlg.cont.add(q).pad(10f).row();
        dlg.buttons.defaults().height(BTN_H).width(100f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            Seq<MusicPlayer.Album> albums = MusicPlayer.albums();
            for (int i = 0; i < albums.size; i++) {
                if (targetAlbum.equals(albums.get(i).name)) {
                    MusicPlayer.removeAlbum(i);
                    break;
                }
            }
            if (targetAlbum.equals(filterAlbum)) filterAlbum = null;
            exitMultiSelect();
            dlg.hide();
            rebuild();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 新建自建专辑弹窗：输入名称并可直接多选初始曲目，支持“创建”或“创建并一键加入播放列表” */
    private void newAlbumDialog() {
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.newAlbum"));
        final Seq<MusicTrack> snapshot = new Seq<>(MusicPlayer.tracks());
        final LinkedHashSet<String> picked = new LinkedHashSet<>();
        final String[] searchQ = {""};

        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(540f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        TextField nameField = new TextField();
        nameField.setMessageText(Core.bundle.get("musicplayer.albumName"));
        dlg.cont.add(nameField).width(paneW).height(BTN_H).pad(6f, 6f, 4f, 6f).row();

        final arc.scene.ui.Label errLbl = new arc.scene.ui.Label(
                MusicBar.bundleOr("musicplayer.albumNameEmpty", "Please enter an album name"), Styles.defaultLabel);
        errLbl.setColor(Color.scarlet);
        errLbl.visible = false;
        nameField.changed(() -> errLbl.visible = false);
        dlg.cont.add(errLbl).width(paneW).left().padBottom(2f).row();

        TextField searchField = new TextField("");
        searchField.setMessageText(MusicBar.bundleOr("musicplayer.search", "Search tracks"));
        Table list = new Table();
        list.top().left();
        list.defaults().pad(2f).left();
        final Seq<String> visibleHashes = new Seq<>();

        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            list.clearChildren();
            visibleHashes.clear();
            String q = searchQ[0] == null ? "" : searchQ[0].trim().toLowerCase();
            int shown = 0;
            for (int i = 0; i < snapshot.size; i++) {
                MusicTrack t = snapshot.get(i);
                if (!q.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(q))) continue;
                shown++;
                boolean avail = MusicPlayer.isTrackAvailableLocally(t);
                final String h = t.cacheHash;
                String label = MusicBar.escapeMarkup(t.name == null ? "?" : t.name);
                if (!avail) {
                    label = "[gray]" + label + " (" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
                }
                CheckBox cb = new CheckBox(label);
                cb.left();
                cb.getLabel().setWrap(false);
                cb.getLabel().setEllipsis(true);
                cb.getLabelCell().minWidth(0f).growX();
                cb.setChecked(picked.contains(h));
                if (!avail) {
                    cb.setDisabled(true);
                    cb.setColor(Color.gray);
                } else {
                    visibleHashes.add(h);
                    cb.changed(() -> {
                        if (cb.isChecked()) picked.add(h);
                        else picked.remove(h);
                    });
                }
                list.add(cb).growX().minWidth(0f).height(30f).row();
            }
            if (shown == 0) {
                list.add(Core.bundle.get("musicplayer.empty")).color(Color.lightGray).pad(8f).row();
            }
        };
        searchField.changed(() -> {
            searchQ[0] = searchField.getText();
            refresh[0].run();
        });

        dlg.cont.table(sRow -> {
            sRow.image(Icon.zoom).size(14f).padRight(4f);
            sRow.add(searchField).growX().height(32f);
            sRow.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
                for (int i = 0; i < visibleHashes.size; i++) picked.add(visibleHashes.get(i));
                refresh[0].run();
            })).width(80f).height(32f).padLeft(4f);
            sRow.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
                picked.clear();
                refresh[0].run();
            })).width(80f).height(32f).padLeft(4f);
        }).width(paneW).padBottom(4f).row();

        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).width(paneW).height(260f).padBottom(4f).row();
        refresh[0].run();

        final arc.func.Cons<Boolean> doCreate = enqueue -> {
            String name = nameField.getText().trim();
            if (name.length() > MusicPlayer.MAX_ALBUM_NAME_LENGTH) {
                name = name.substring(0, MusicPlayer.MAX_ALBUM_NAME_LENGTH);
            }
            if (name.isEmpty()) {
                errLbl.visible = true;
                return;
            }
            MusicPlayer.Album created = MusicPlayer.createAlbumWithTracks(name, picked);
            if (created == null) {
                errLbl.visible = true;
                return;
            }
            filterAlbum = created.name;
            if (enqueue) {
                MusicPlayer.EnqueueResult res = MusicPlayer.addAlbumToPlaylist(created.name, true);
                showEnqueueToast(res);
            }
            dlg.hide();
            rebuild();
        };

        dlg.buttons.defaults().height(BTN_H).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> doCreate.get(false))).width(110f);
        TextButton createAndEnqueue = textBtn(
                MusicBar.bundleOr("musicplayer.createAndEnqueue", "Create & Queue"),
                () -> doCreate.get(true));
        createAndEnqueue.setColor(Pal.accent);
        dlg.buttons.add(createAndEnqueue).width(160f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(100f);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 播放列表多选加歌弹窗：从曲库批量勾选多首曲目加入播放列表 */
    private void playlistPickTracksDialog() {
        final Seq<MusicTrack> snapshot = new Seq<>(MusicPlayer.tracks());
        final LinkedHashSet<String> picked = new LinkedHashSet<>();
        final String[] searchQ = {""};

        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.multiAddToPlaylist", "Multi-Add to Playlist"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(540f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        TextField searchField = new TextField("");
        searchField.setMessageText(MusicBar.bundleOr("musicplayer.search", "Search tracks"));
        Table list = new Table();
        list.top().left();
        list.defaults().pad(2f).left();
        final Seq<String> visibleHashes = new Seq<>();

        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            list.clearChildren();
            visibleHashes.clear();
            String q = searchQ[0] == null ? "" : searchQ[0].trim().toLowerCase();
            int shown = 0;
            for (int i = 0; i < snapshot.size; i++) {
                MusicTrack t = snapshot.get(i);
                if (!q.isEmpty() && (t.name == null || !t.name.toLowerCase().contains(q))) continue;
                shown++;
                boolean avail = MusicPlayer.isTrackAvailableLocally(t);
                boolean inPl = MusicPlayer.isInPlaylist(t.cacheHash);
                final String h = t.cacheHash;
                String label = MusicBar.escapeMarkup(t.name == null ? "?" : t.name);
                if (!avail) {
                    label = "[gray]" + label + " (" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
                } else if (inPl) {
                    label = label + " [accent](" + MusicBar.bundleOr("musicplayer.inPlaylistTag", "In playlist") + ")[]";
                }
                CheckBox cb = new CheckBox(label);
                cb.left();
                cb.getLabel().setWrap(false);
                cb.getLabel().setEllipsis(true);
                cb.getLabelCell().minWidth(0f).growX();
                cb.setChecked(picked.contains(h));
                if (!avail) {
                    cb.setDisabled(true);
                    cb.setColor(Color.gray);
                } else {
                    visibleHashes.add(h);
                    cb.changed(() -> {
                        if (cb.isChecked()) picked.add(h);
                        else picked.remove(h);
                    });
                }
                list.add(cb).growX().minWidth(0f).height(30f).row();
            }
            if (shown == 0) {
                list.add(Core.bundle.get("musicplayer.empty")).color(Color.lightGray).pad(8f).row();
            }
        };
        searchField.changed(() -> {
            searchQ[0] = searchField.getText();
            refresh[0].run();
        });

        dlg.cont.table(sRow -> {
            sRow.image(Icon.zoom).size(14f).padRight(4f);
            sRow.add(searchField).growX().height(32f);
            sRow.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
                for (int i = 0; i < visibleHashes.size; i++) picked.add(visibleHashes.get(i));
                refresh[0].run();
            })).width(80f).height(32f).padLeft(4f);
            sRow.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
                picked.clear();
                refresh[0].run();
            })).width(80f).height(32f).padLeft(4f);
        }).width(paneW).padBottom(4f).row();

        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).width(paneW).height(300f).padBottom(4f).row();
        refresh[0].run();

        dlg.buttons.defaults().height(BTN_H).width(120f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            if (!picked.isEmpty()) {
                MusicPlayer.EnqueueResult res = MusicPlayer.addToPlaylist(picked);
                if (res.added > 0 || res.alreadyInPlaylist > 0) {
                    MusicPlayer.activatePlaylist(true);
                }
                showEnqueueToast(res);
            }
            dlg.hide();
            rebuildScopeActionBar();
            rebuildRows();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 将多选的曲目批量加入已有专辑或新建专辑 */
    private void batchAddToAlbumDialog() {
        final LinkedHashSet<String> hashes = new LinkedHashSet<>(multiSelected);
        if (hashes.isEmpty()) return;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.addSelectedToAlbum", "Add to Album"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(460f, Math.max(300f, Core.graphics.getWidth() / scl - 80f));

        TextField newName = new TextField();
        newName.setMessageText(Core.bundle.get("musicplayer.albumName"));
        dlg.cont.table(r -> {
            r.add(newName).growX().height(BTN_H);
            r.add(textBtn(MusicBar.bundleOr("musicplayer.newAndAdd", "Create & Add"), () -> {
                String n = newName.getText().trim();
                if (n.length() > MusicPlayer.MAX_ALBUM_NAME_LENGTH) n = n.substring(0, MusicPlayer.MAX_ALBUM_NAME_LENGTH);
                if (n.isEmpty()) return;
                MusicPlayer.Album a = MusicPlayer.createAlbumWithTracks(n, hashes);
                if (a != null) {
                    showToast(bundleFormat("musicplayer.batchAddedToAlbum", "Added {0} tracks to \"{1}\"", hashes.size(), a.name));
                    exitMultiSelect();
                    filterAlbum = a.name;
                    dlg.hide();
                    rebuild();
                }
            })).width(120f).height(BTN_H).padLeft(4f);
        }).width(paneW).pad(6f).row();

        Table list = new Table();
        list.top();
        Seq<MusicPlayer.Album> albums = MusicPlayer.albums();
        if (albums.size == 0) {
            list.add(Core.bundle.get("musicplayer.noAlbum")).color(Color.lightGray).pad(8f).row();
        }
        for (int i = 0; i < albums.size; i++) {
            final String albumName = albums.get(i).name;
            TextButton b = textBtn(MusicBar.escapeMarkup(albumName), () -> {
                for (String h : hashes) {
                    MusicPlayer.addTrackHashToAlbum(albumName, h);
                }
                showToast(bundleFormat("musicplayer.batchAddedToAlbum", "Added {0} tracks to \"{1}\"", hashes.size(), albumName));
                exitMultiSelect();
                dlg.hide();
                rebuildScopeActionBar();
                rebuildBatchBar();
                rebuildRows();
            });
            b.getLabel().setEllipsis(true);
            list.add(b).growX().height(BTN_H).pad(2f).row();
        }
        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        dlg.cont.add(pane).width(paneW).height(200f).pad(4f).row();
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 分享专辑弹窗：支持复制分享码与向同局联机玩家实时广播 */
    private void shareAlbumDialog(String albumName) {
        MusicPlayer.Album album = MusicPlayer.findAlbum(albumName);
        if (album == null) return;
        MusicPlayer.reconcileAlbumRefs(album);
        MusicAlbumShare.SharedAlbum shared = MusicPlayer.buildSharedAlbum(albumName);
        if (shared == null || shared.tracks.isEmpty()) {
            showToast(MusicBar.bundleOr("musicplayer.shareAlbumEmpty", "Album has no tracks to share"));
            return;
        }
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.shareAlbum", "Share Album"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(540f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        dlg.cont.add("[accent]" + MusicBar.escapeMarkup(shared.name) + "[]  [gray]("
                + bundleFormat("musicplayer.trackCountSimple", "{0} tracks", shared.tracks.size()) + ")[]")
                .width(paneW).left().pad(4f).row();
        arc.scene.ui.Label hint = new arc.scene.ui.Label(
                MusicBar.bundleOr("musicplayer.shareAlbumHint",
                        "Local audio paths are never shared. Receivers without matching local music will see those tracks grayed out."),
                Styles.defaultLabel);
        hint.setColor(Color.lightGray);
        hint.setWrap(true);
        dlg.cont.add(hint).width(paneW).left().pad(2f, 4f, 6f, 4f).row();

        Table preview = new Table();
        preview.top().left();
        preview.defaults().pad(2f).left();
        for (int i = 0; i < shared.tracks.size(); i++) {
            MusicAlbumShare.TrackRef ref = shared.tracks.get(i);
            boolean avail = MusicPlayer.isRefAvailableLocally(ref);
            String line = (i + 1) + ". " + MusicBar.escapeMarkup(ref.name);
            if (!avail) {
                line = "[gray]" + line + " (" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + ")[]";
            }
            arc.scene.ui.Label lbl = new arc.scene.ui.Label(line, Styles.outlineLabel);
            lbl.setColor(avail ? Color.white : Color.gray);
            lbl.setEllipsis(true);
            preview.add(lbl).width(paneW - 24f).left().row();
        }
        ScrollPane pane = new ScrollPane(preview, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).width(paneW).height(220f).padBottom(6f).row();

        dlg.buttons.defaults().height(BTN_H).pad(4f);
        TextButton copyBtn = textBtn(MusicBar.bundleOr("musicplayer.copyShareCode", "Copy Share Code"), () -> {
            String code = MusicPlayer.encodeAlbumShareCode(albumName);
            if (code == null) {
                showToast(MusicBar.bundleOr("musicplayer.shareEncodeFail", "Failed to encode album share code"));
                return;
            }
            Core.app.setClipboardText(code);
            showToast(bundleFormat("musicplayer.shareCodeCopied", "Copied share code ({0} tracks)", shared.tracks.size()));
        });
        copyBtn.setColor(Pal.accent);
        dlg.buttons.add(copyBtn).width(150f);

        boolean netActive = mindustry.Vars.net != null && mindustry.Vars.net.active();
        TextButton netBtn = textBtn(MusicBar.bundleOr("musicplayer.shareToPlayers", "Share to Players"), () -> {
            if (!MusicPlayer.canShare()) {
                showToast(MusicBar.bundleOr("musicplayer.shareDisabledHint", "Enable 'Share with others' first"));
                return;
            }
            if (MusicNetwork.shareAlbum(albumName)) {
                showToast(bundleFormat("musicplayer.shareSentToast", "Shared album \"{0}\" with players", shared.name));
                dlg.hide();
            } else {
                showToast(MusicBar.bundleOr("musicplayer.shareSendFail", "Failed to share album over network"));
            }
        });
        netBtn.setDisabled(!netActive);
        dlg.buttons.add(netBtn).width(150f);

        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(96f);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 导入分享专辑弹窗：展示同局玩家发来的分享收件箱 + 粘贴分享码导入 */
    private void importSharedAlbumDialog() {
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.importShared", "Import Shared Album"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(560f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        // 1) 同局联机收到的分享专辑收件箱
        final Table inboxTable = new Table();
        inboxTable.top().left();
        inboxTable.defaults().pad(2f).left();
        final Runnable[] refreshInbox = new Runnable[1];
        refreshInbox[0] = () -> {
            inboxTable.clearChildren();
            Seq<MusicAlbumShare.SharedAlbum> received = MusicNetwork.receivedAlbums();
            if (received.size == 0) {
                arc.scene.ui.Label empty = new arc.scene.ui.Label(
                        MusicBar.bundleOr("musicplayer.noReceivedShares", "No albums received from players yet."),
                        Styles.defaultLabel);
                empty.setColor(Color.gray);
                inboxTable.add(empty).pad(6f).left().row();
                return;
            }
            for (int i = 0; i < received.size; i++) {
                final int idx = i;
                final MusicAlbumShare.SharedAlbum sa = received.get(i);
                int avail = 0;
                for (MusicAlbumShare.TrackRef r : sa.tracks) {
                    if (MusicPlayer.isRefAvailableLocally(r)) avail++;
                }
                int miss = sa.tracks.size() - avail;
                Table row = new Table();
                row.background(i % 2 == 0 ? Styles.grayPanel : Styles.grayPanelDark);
                row.margin(4f);
                String info = "[accent]" + MusicBar.escapeMarkup(sa.name) + "[]  [gray]"
                        + bundleFormat("musicplayer.sharedRowMeta", "from {0} · {1} avail / {2} missing",
                        MusicBar.escapeMarkup(sa.sender == null ? "?" : sa.sender), avail, miss) + "[]";
                arc.scene.ui.Label lbl = new arc.scene.ui.Label(info, Styles.outlineLabel);
                lbl.setEllipsis(true);
                row.add(lbl).growX().minWidth(0f).left().padRight(6f);
                row.add(textBtn(MusicBar.bundleOr("musicplayer.previewImport", "Preview"), () -> {
                    dlg.hide();
                    previewSharedAlbumDialog(sa, idx);
                })).width(86f).height(BTN_H - 2f).padRight(2f);
                ImageButton del = new ImageButton(Icon.trash, Styles.cleari);
                del.resizeImage(15f);
                del.clicked(() -> {
                    MusicNetwork.removeReceivedAlbum(idx);
                    refreshInbox[0].run();
                    rebuildScopeActionBar();
                });
                row.add(del).size(28f);
                inboxTable.add(row).width(paneW - 12f).row();
            }
        };
        refreshInbox[0].run();

        dlg.cont.add("[accent]" + MusicBar.bundleOr("musicplayer.receivedSharesTitle", "Received from Players") + "[]")
                .width(paneW).left().pad(4f, 4f, 2f, 4f).row();
        ScrollPane inboxPane = new ScrollPane(inboxTable, Styles.defaultPane);
        inboxPane.setScrollingDisabled(true, false);
        inboxPane.setFadeScrollBars(false);
        dlg.cont.add(inboxPane).width(paneW).height(140f).padBottom(8f).row();

        // 2) 通过剪贴板 / 分享码导入
        dlg.cont.add("[accent]" + MusicBar.bundleOr("musicplayer.importByCodeTitle", "Import by Share Code") + "[]")
                .width(paneW).left().pad(2f, 4f, 2f, 4f).row();
        TextField codeField = new TextField("");
        codeField.setMessageText(MusicBar.bundleOr("musicplayer.shareCodePlaceholder", "Paste SILICON-ALBUM-V1:..."));
        final arc.scene.ui.Label errLbl = new arc.scene.ui.Label(
                MusicBar.bundleOr("musicplayer.invalidShareCode", "Invalid or corrupted album share code"),
                Styles.defaultLabel);
        errLbl.setColor(Color.scarlet);
        errLbl.visible = false;
        codeField.changed(() -> errLbl.visible = false);

        dlg.cont.table(cRow -> {
            cRow.add(codeField).growX().height(BTN_H);
            cRow.add(textBtn(MusicBar.bundleOr("musicplayer.paste", "Paste"), () -> {
                String clip = Core.app.getClipboardText();
                if (clip != null) {
                    codeField.setText(clip.trim());
                    errLbl.visible = false;
                }
            })).width(84f).height(BTN_H).padLeft(4f);
        }).width(paneW).padBottom(2f).row();
        dlg.cont.add(errLbl).width(paneW).left().padBottom(6f).row();

        dlg.buttons.defaults().height(BTN_H).pad(4f);
        TextButton parseBtn = textBtn(MusicBar.bundleOr("musicplayer.parseShareCode", "Parse & Preview"), () -> {
            MusicAlbumShare.SharedAlbum decoded = MusicAlbumShare.decodeCode(codeField.getText());
            if (decoded == null || decoded.tracks.isEmpty()) {
                errLbl.visible = true;
                return;
            }
            dlg.hide();
            previewSharedAlbumDialog(decoded, -1);
        });
        parseBtn.setColor(Pal.accent);
        dlg.buttons.add(parseBtn).width(150f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(100f);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 预览即将导入的分享专辑：本地已有音乐高亮白字、本地无音乐显示灰色，支持导入或导入并加入播放列表 */
    private void previewSharedAlbumDialog(MusicAlbumShare.SharedAlbum shared, int inboxIndex) {
        if (shared == null || shared.tracks.isEmpty()) return;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.previewSharedTitle", "Preview Shared Album"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(560f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        TextField nameField = new TextField(MusicPlayer.uniqueAlbumName(shared.name));
        nameField.setMessageText(Core.bundle.get("musicplayer.albumName"));
        dlg.cont.table(nRow -> {
            nRow.add(Core.bundle.get("musicplayer.albumName") + ":").padRight(6f);
            nRow.add(nameField).growX().height(BTN_H);
        }).width(paneW).pad(4f).row();

        int availCount = 0;
        int missCount = 0;
        Table list = new Table();
        list.top().left();
        list.defaults().pad(2f).left();
        for (int i = 0; i < shared.tracks.size(); i++) {
            MusicAlbumShare.TrackRef ref = shared.tracks.get(i);
            boolean avail = MusicPlayer.isRefAvailableLocally(ref);
            if (avail) availCount++;
            else missCount++;

            Table row = new Table();
            if (i % 2 == 1) row.background(Styles.grayPanelDark);
            row.margin(2f, 4f, 2f, 4f);
            String label = (i + 1) + ". " + MusicBar.escapeMarkup(ref.name);
            arc.scene.ui.Label nameLbl = new arc.scene.ui.Label(avail ? label : "[gray]" + label + "[]", Styles.outlineLabel);
            nameLbl.setColor(avail ? Color.white : Color.gray);
            nameLbl.setEllipsis(true);
            row.add(nameLbl).growX().minWidth(0f).left().padRight(8f);

            String status = avail
                    ? "[accent]" + MusicBar.bundleOr("musicplayer.availableLocal", "Available") + "[]"
                    : "[gray]" + MusicBar.bundleOr("musicplayer.missingLocal", "Missing locally") + "[]";
            arc.scene.ui.Label statusLbl = new arc.scene.ui.Label(status, Styles.outlineLabel);
            statusLbl.setColor(avail ? Pal.accent : Color.gray);
            row.add(statusLbl).width(108f).right();
            list.add(row).width(paneW - 14f).row();
        }

        String summary = bundleFormat("musicplayer.previewShareSummary",
                "Total {0}: {1} available, {2} missing locally (shown gray)",
                shared.tracks.size(), availCount, missCount);
        arc.scene.ui.Label sumLbl = new arc.scene.ui.Label(summary, Styles.outlineLabel);
        sumLbl.setColor(missCount > 0 ? Color.lightGray : Pal.accent);
        dlg.cont.add(sumLbl).width(paneW).left().pad(2f, 4f, 4f, 4f).row();

        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).width(paneW).height(260f).padBottom(6f).row();

        final arc.func.Cons<Boolean> doImport = enqueue -> {
            String target = nameField.getText().trim();
            MusicPlayer.ImportAlbumResult res = MusicPlayer.importSharedAlbum(shared, target);
            if (res == null) {
                showToast(MusicBar.bundleOr("musicplayer.importShareFail", "Failed to import shared album"));
                return;
            }
            if (inboxIndex >= 0) {
                MusicNetwork.removeReceivedAlbum(inboxIndex);
            }
            filterAlbum = res.albumName;
            if (enqueue) {
                MusicPlayer.EnqueueResult eq = MusicPlayer.addAlbumToPlaylist(res.albumName, true);
                showToast(bundleFormat("musicplayer.importAndEnqueueDone",
                        "Imported \"{0}\" ({1} queued, {2} missing)", res.albumName, eq.added, res.missing));
            } else {
                showToast(bundleFormat("musicplayer.importShareDone",
                        "Imported album \"{0}\" ({1} available, {2} missing)", res.albumName, res.available, res.missing));
            }
            dlg.hide();
            rebuild();
        };

        dlg.buttons.defaults().height(BTN_H).pad(4f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.importAlbumOnly", "Import Album"),
                () -> doImport.get(false))).width(132f);
        TextButton impAndQueue = textBtn(MusicBar.bundleOr("musicplayer.importAndEnqueue", "Import & Queue"),
                () -> doImport.get(true));
        impAndQueue.setColor(Pal.accent);
        dlg.buttons.add(impAndQueue).width(150f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(96f);
        dlg.closeOnBack();
        dlg.show();
    }

    private void removeTrack(String trackHash) {
        MusicTrack t = MusicPlayer.trackByHash(trackHash);
        if (t == null) return;
        String name = t.name == null ? "" : t.name;
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.confirm"));
        String q = MusicBar.bundleOr("musicplayer.deleteConfirm", "Delete this track?");
        dlg.cont.add(q + "\n[accent]" + MusicBar.escapeMarkup(name) + "[]").pad(10f).row();
        dlg.buttons.defaults().height(BTN_H).width(100f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            int curIdx = MusicPlayer.indexOfHash(trackHash);
            if (curIdx >= 0) MusicPlayer.removeTrack(curIdx);
            rebuildRows();
            dlg.hide();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 批量导入完成后的信息确认弹窗：逐条列出文件名/大小/时长（包进 ScrollPane 防止导入多首时撑出屏幕） */
    private void showImportResult(Seq<MusicTrack> added, Runnable afterClose) {
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.importResult"));
        Table list = new Table();
        list.top();
        list.defaults().pad(1f);
        for (MusicTrack t : added) {
            String info = trackInfoLabel(t);
            String safe = MusicBar.escapeMarkup(t.name);
            String line = "[accent]>[] " + safe + (info.isEmpty() ? "" : "  [gray]" + info + "[]");
            list.add(new arc.scene.ui.Label(line, Styles.defaultLabel)).growX().left().row();
        }
        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setFadeScrollBars(false);
        float paneH = Math.min(360f, Math.max(120f, added.size * 28f + 24f));
        dlg.cont.add(pane).growX().height(paneH).pad(10f);
        TextButton ok = textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            dlg.hide();
            if (afterClose != null) afterClose.run();
        });
        dlg.buttons.add(ok).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 在「当前筛选专辑」或「播放列表」下导入的新曲自动归入该视图（导入完成即出现在当前列表） */
    private void autoAddToCurrentAlbum(MusicTrack t) {
        if (t == null) return;
        if (isViewingPlaylist()) {
            MusicPlayer.addToPlaylist(t.cacheHash);
        } else if (isViewingCustomAlbum()) {
            MusicPlayer.addTrackHashToAlbum(filterAlbum, t.cacheHash);
        }
    }

    private void showAddDialog() {
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.addTitle"));
        dlg.cont.table(t -> {
            addIconButton(t, Icon.book, "musicplayer.addInternal", () -> {
                dlg.hide();
                internalPickTracksDialog(); // 与「从列表选取曲目」同一形式（多选）
            });
            addIconButton(t, Icon.link, "musicplayer.addUrl", () -> {
                dlg.hide();
                showSourceInput(MusicTrack.URL);
            });
            addIconButton(t, Icon.file, "musicplayer.addLocal", () -> {
                dlg.hide();
                showSourceInput(MusicTrack.LOCAL);
            });
            if (isViewingPlaylist()) {
                addIconButton(t, Icon.list, "musicplayer.multiAddToPlaylist", () -> {
                    dlg.hide();
                    playlistPickTracksDialog();
                });
            } else if (isViewingCustomAlbum()) {
                String safe = MusicBar.escapeMarkup(filterAlbum);
                // 已选中专辑时，多一个「从曲目列表多选」入口（用户需求：添加曲目时可从播放器列表里挑、可多选）
                addIconButton(t, Icon.list, "musicplayer.pickTracks", () -> {
                    dlg.hide();
                    albumPickTracksDialog(filterAlbum);
                });
                t.add("[gray]" + Core.bundle.get("musicplayer.importToAlbum") + ": [accent]" + safe + "[]")
                        .growX().padTop(6f);
            }
        }).pad(10f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 导入界面用的图标+文字按钮（本 arc 的 TextButton 无「图标+文案」构造器，用表内 Image+TextButton 拼装）。
     *  这里是「菜单项」而不是普通动作按钮，因此保持更高的行高（48），仅文字字号与其它按钮统一。 */
    private static void addIconButton(Table parent, arc.scene.style.Drawable icon, String bundleKey, Runnable action) {
        Table row = new Table();
        arc.scene.ui.Image img = new arc.scene.ui.Image(icon);
        img.setColor(Color.lightGray);
        row.add(img).size(24f).padRight(8f);
        row.add(textBtn(Core.bundle.get(bundleKey), action)).width(216f).height(48f);
        parent.add(row).pad(3f).row();
    }

    /**
     * 内置曲目的**多选**弹窗：与「从列表选取曲目」同一形式（勾选框 + 全选/全不选 + 确定）。
     * <p>
     * 内置曲目本来就已经在曲库里（ensureInternalTracks），所以「添加」的语义是：
     * <ul>
     *   <li>已选中专辑 → 把勾选的内置曲目批量加入该专辑；</li>
     *   <li>没选专辑 → 播放第一个勾选项（保留原来「点一首就播」的用途）。</li>
     * </ul>
     */
    private void internalPickTracksDialog() {
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.addInternal"));
        String[] keysRaw = MusicPlayer.internalKeys();
        final String[] keys = keysRaw == null ? new String[0] : keysRaw; // 必须 effectively final：确定按钮的 lambda 会捕获它
        Table list = new Table();
        list.top();
        list.defaults().pad(2f).left();
        final boolean[] checked = new boolean[keys.length];
        final Seq<CheckBox> boxes = new Seq<>();
        for (int i = 0; i < keys.length; i++) {
            final String k = keys[i];
            String label;
            try { String v = Core.bundle.get("music." + k); label = (v != null && !v.contains("??")) ? v : k; } catch (Exception e) { label = k; }
            final int idx = i;
            MusicTrack t = MusicPlayer.trackByHash("int-" + k);
            checked[i] = t != null && (isViewingPlaylist()
                    ? MusicPlayer.isInPlaylist(t.cacheHash)
                    : (isViewingCustomAlbum() && isInAlbum(filterAlbum, t.cacheHash)));
            CheckBox cb = new CheckBox(MusicBar.escapeMarkup(label));
            cb.setChecked(checked[i]);
            cb.changed(() -> checked[idx] = cb.isChecked());
            boxes.add(cb);
            list.add(cb).growX().row();
        }
        if (isViewingPlaylist()) {
            dlg.cont.add(Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                    + MusicBar.escapeMarkup(MusicBar.bundleOr("musicplayer.playlist", "Playlist")) + "[]").pad(8f).row();
        } else if (isViewingCustomAlbum()) {
            dlg.cont.add(Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                    + MusicBar.escapeMarkup(filterAlbum) + "[]").pad(8f).row();
        }
        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).growX().height(320f).pad(4f).row();
        dlg.cont.table(row -> {
            row.defaults().height(BTN_H).pad(2f);
            row.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
                for (int i = 0; i < checked.length; i++) { checked[i] = true; boxes.get(i).setChecked(true); }
            })).growX();
            row.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
                for (int i = 0; i < checked.length; i++) { checked[i] = false; boxes.get(i).setChecked(false); }
            })).growX();
        }).growX().padTop(4f).row();
        dlg.buttons.defaults().height(BTN_H).width(120f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            int firstIdx = -1;
            for (int i = 0; i < keys.length; i++) {
                MusicTrack t = MusicPlayer.trackByHash("int-" + keys[i]);
                if (t == null) continue;
                if (isViewingPlaylist()) {
                    boolean was = MusicPlayer.isInPlaylist(t.cacheHash);
                    if (checked[i] && !was) MusicPlayer.addToPlaylist(t.cacheHash);
                    else if (!checked[i] && was) MusicPlayer.removeFromPlaylist(t.cacheHash);
                } else if (isViewingCustomAlbum()) {
                    // **两个方向都要处理**：勾选 → 加入专辑；取消勾选 → 从专辑移除。
                    // 上一版只处理勾选项（if (!checked[i]) continue），导致「取消勾选后不会从专辑删除」。
                    boolean was = isInAlbum(filterAlbum, t.cacheHash);
                    if (checked[i] && !was) MusicPlayer.addTrackHashToAlbum(filterAlbum, t.cacheHash);
                    else if (!checked[i] && was) MusicPlayer.removeTrackHashFromAlbum(filterAlbum, t.cacheHash);
                }
                if (checked[i] && firstIdx < 0) firstIdx = MusicPlayer.tracks().indexOf(t);
            }
            dlg.hide();
            if (isViewingPlaylist() || isViewingCustomAlbum()) rebuildRows();
            else if (firstIdx >= 0) MusicPlayer.play(firstIdx);
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }



    /** 批量导入本地音频文件并在主弹窗仍打开时刷新列表与展示导入结果 */
    private void importLocalFiles(Seq<arc.files.Fi> picked) {
        Seq<MusicTrack> added = new Seq<>();
        for (arc.files.Fi f : picked) {
            String src = f.absolutePath();
            if (src == null || src.isEmpty()) continue;
            MusicTrack t = MusicPlayer.addTrack(MusicTrack.LOCAL, src, f.name());
            if (t != null) {
                added.add(t);
                autoAddToCurrentAlbum(t);
            }
        }
        // 若在文件框打开期间主弹窗已被关闭，不再重新弹出或强行重建
        if (!this.isShown() || this.getScene() != Core.scene) return;
        if (added.size > 0) {
            this.rebuild();
            // 本地导入不退出导入界面：确认结果后重新弹出导入界面，便于继续追加
            showImportResult(added, this::showAddDialog);
        } else {
            showAddDialog();
        }
    }

    /**
     * 桌面端游戏内多选音频文件浏览器：
     * 替代会同进程加载 Windows comdlg32/IFileOpenDialog 的系统文件框，彻底避免在文件选择窗口中
     * 右键弹出资源管理器外壳菜单时触发 DPI 缩放异常（游戏窗口变小）及 COM/音频上下文损坏（后续无法播音乐）。
     */
    private void localFilePickerDialog() {
        final String CFG_LAST_DIR = "musicplayer.lastDir";
        final BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.addLocal"));
        dlg.cont.background(Styles.black6);
        dlg.cont.margin(8f);

        final File[] curDir = {
            LocalAudioFiles.resolveInitialDir(
                Core.settings.getString(CFG_LAST_DIR, ""),
                System.getProperty("user.home", "")
            )
        };
        final LinkedHashSet<String> selectedPaths = new LinkedHashSet<>();
        final Seq<File> visibleAudioFiles = new Seq<>();
        final Seq<CheckBox> visibleBoxes = new Seq<>();
        final String[] fileFilter = {""};

        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(680f, Math.max(360f, Core.graphics.getWidth() / scl - 64f));
        float paneH = Math.min(360f, Math.max(180f, Core.graphics.getHeight() / scl * 0.42f));

        final TextField pathField = new TextField(curDir[0].getAbsolutePath());
        pathField.setMessageText(MusicBar.bundleOr("musicplayer.filePathHint", "Enter folder or audio file path"));
        final arc.scene.ui.Label pathErr = new arc.scene.ui.Label(
                MusicBar.bundleOr("musicplayer.fileNotFound", "Path does not exist"), Styles.defaultLabel);
        pathErr.setColor(Color.scarlet);
        pathErr.visible = false;

        final TextField searchField = new TextField("");
        searchField.setMessageText(MusicBar.bundleOr("musicplayer.fileFilter", "Filter files..."));
        final ImageButton clearFilterBtn = new ImageButton(Icon.cancel, Styles.cleari);
        clearFilterBtn.visible = false;

        final Table listTable = new Table();
        listTable.top().left();
        listTable.defaults().pad(2f).left();
        final ScrollPane filePane = new ScrollPane(listTable, Styles.defaultPane);
        filePane.setScrollingDisabled(true, false);
        filePane.setFadeScrollBars(false);

        final TextButton confirmBtn = textBtn(Core.bundle.get("musicplayer.confirm"), null);
        final Runnable refreshConfirm = () -> {
            if (selectedPaths.isEmpty()) {
                confirmBtn.setText(Core.bundle.get("musicplayer.confirm"));
            } else {
                confirmBtn.setText(bundleFormat("musicplayer.fileSelected", "Confirm ({0})", selectedPaths.size()));
            }
        };

        final Runnable[] refreshList = new Runnable[1];
        final arc.func.Cons<File> navigateTo = dir -> {
            if (dir == null || !dir.isDirectory()) return;
            curDir[0] = dir;
            Core.settings.put(CFG_LAST_DIR, dir.getAbsolutePath());
            pathField.setText(dir.getAbsolutePath());
            pathErr.visible = false;
            fileFilter[0] = "";
            searchField.setText("");
            clearFilterBtn.visible = false;
            refreshList[0].run();
            filePane.setScrollYForce(0f);
        };

        refreshList[0] = () -> {
            listTable.clearChildren();
            visibleAudioFiles.clear();
            visibleBoxes.clear();
            File dir = curDir[0];
            File parent = dir.getParentFile();
            if (parent != null) {
                TextButton upRow = new TextButton("..", Styles.flatt);
                upRow.getLabel().setAlignment(Align.left);
                upRow.clicked(() -> navigateTo.get(parent));
                listTable.table(r -> {
                    r.image(Icon.up).size(18f).color(Pal.accent).padRight(6f);
                    r.add(upRow).growX().height(32f);
                }).growX().row();
            }
            List<File> entries = LocalAudioFiles.listEntries(dir, fileFilter[0]);
            if (entries.isEmpty()) {
                arc.scene.ui.Label empty = new arc.scene.ui.Label(
                        MusicBar.bundleOr("musicplayer.fileEmpty", "No supported audio files in this folder."),
                        Styles.defaultLabel);
                empty.setColor(Color.gray);
                listTable.add(empty).pad(12f).left().row();
            } else {
                for (final File entry : entries) {
                    if (entry.isDirectory()) {
                        TextButton dirBtn = new TextButton(MusicBar.escapeMarkup(entry.getName()) + "/", Styles.flatt);
                        dirBtn.getLabel().setWrap(false);
                        dirBtn.getLabel().setEllipsis(true);
                        dirBtn.getLabel().setAlignment(Align.left);
                        dirBtn.getLabelCell().minWidth(0f).growX();
                        dirBtn.clicked(() -> navigateTo.get(entry));
                        listTable.table(r -> {
                            r.image(Icon.folder).size(18f).color(Pal.accent).padRight(6f);
                            r.add(dirBtn).growX().minWidth(0f).height(32f);
                        }).growX().row();
                    } else {
                        final String absPath = entry.getAbsolutePath();
                        CheckBox cb = new CheckBox(MusicBar.escapeMarkup(entry.getName()));
                        cb.left();
                        cb.getLabel().setWrap(false);
                        cb.getLabel().setEllipsis(true);
                        cb.getLabelCell().minWidth(0f).growX();
                        cb.setChecked(selectedPaths.contains(absPath));
                        cb.changed(() -> {
                            if (cb.isChecked()) selectedPaths.add(absPath);
                            else selectedPaths.remove(absPath);
                            refreshConfirm.run();
                        });
                        visibleAudioFiles.add(entry);
                        visibleBoxes.add(cb);
                        arc.scene.ui.Label sizeLbl = new arc.scene.ui.Label(
                                LocalAudioFiles.formatFileSize(entry.length()), Styles.outlineLabel);
                        sizeLbl.setColor(Color.gray);
                        sizeLbl.setAlignment(Align.right);
                        listTable.table(r -> {
                            r.add(cb).growX().minWidth(0f).height(32f).left();
                            r.add(sizeLbl).width(68f).padLeft(8f).right();
                        }).growX().row();
                    }
                }
            }
            refreshConfirm.run();
        };

        // 快捷位置栏（上级 + 主目录/音乐/桌面/下载 + 盘符）
        Table quickBar = new Table();
        quickBar.left();
        quickBar.defaults().height(BTN_H).pad(2f);
        quickBar.add(textBtn(MusicBar.bundleOr("musicplayer.fileUp", "Up"), () -> {
            File p = curDir[0].getParentFile();
            if (p != null) navigateTo.get(p);
        })).padRight(4f);
        for (final LocalAudioFiles.QuickLocation loc : LocalAudioFiles.quickLocations(System.getProperty("user.home", ""))) {
            String label;
            if ("home".equals(loc.kind)) label = MusicBar.bundleOr("musicplayer.fileHome", "Home");
            else if ("music".equals(loc.kind)) label = MusicBar.bundleOr("musicplayer.fileMusic", "Music");
            else if ("desktop".equals(loc.kind)) label = MusicBar.bundleOr("musicplayer.fileDesktop", "Desktop");
            else if ("downloads".equals(loc.kind)) label = MusicBar.bundleOr("musicplayer.fileDownloads", "Downloads");
            else if (loc.kind.startsWith("root:")) label = loc.kind.substring(5);
            else label = loc.dir.getName();
            TextButton qBtn = textBtn(MusicBar.escapeMarkup(label), () -> navigateTo.get(loc.dir));
            quickBar.add(qBtn).padRight(2f);
        }
        ScrollPane quickPane = new ScrollPane(quickBar, Styles.defaultPane);
        quickPane.setScrollingDisabled(false, true);
        quickPane.setFadeScrollBars(true);
        dlg.cont.add(quickPane).width(paneW).height(BTN_H + 10f).padBottom(4f).row();

        // 路径输入与跳转栏
        final Runnable goAction = () -> {
            File target = LocalAudioFiles.resolvePathInput(pathField.getText(), curDir[0]);
            if (target == null) {
                pathErr.visible = true;
                return;
            }
            if (target.isDirectory()) {
                pathErr.visible = false;
                navigateTo.get(target);
            } else if (target.isFile() && LocalAudioFiles.isSupportedAudioName(target.getName())) {
                pathErr.visible = false;
                selectedPaths.add(target.getAbsolutePath());
                File parent = target.getParentFile();
                if (parent != null && parent.isDirectory()) {
                    navigateTo.get(parent);
                } else {
                    refreshConfirm.run();
                }
            } else {
                pathErr.visible = true;
            }
        };
        pathField.changed(() -> pathErr.visible = false);
        pathField.addListener(new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, KeyCode keycode) {
                if (keycode == KeyCode.enter) {
                    goAction.run();
                    return true;
                }
                return false;
            }
        });
        dlg.cont.table(pRow -> {
            pRow.add(pathField).growX().height(BTN_H);
            pRow.add(textBtn(MusicBar.bundleOr("musicplayer.fileGo", "Go"), goAction)).width(72f).height(BTN_H).padLeft(4f);
        }).width(paneW).padBottom(2f).row();
        dlg.cont.add(pathErr).width(paneW).left().padBottom(2f).row();

        // 当前目录筛选 + 全选/全不选
        clearFilterBtn.clicked(() -> {
            fileFilter[0] = "";
            searchField.setText("");
            clearFilterBtn.visible = false;
            refreshList[0].run();
        });
        searchField.changed(() -> {
            fileFilter[0] = searchField.getText();
            clearFilterBtn.visible = !fileFilter[0].isEmpty();
            refreshList[0].run();
        });
        dlg.cont.table(fRow -> {
            fRow.image(Icon.zoom).size(14f).padRight(4f);
            fRow.add(searchField).growX().height(32f);
            fRow.add(clearFilterBtn).size(28f).padLeft(4f);
            fRow.add(textBtn(Core.bundle.get("musicplayer.selectAll"), () -> {
                for (int i = 0; i < visibleAudioFiles.size; i++) {
                    selectedPaths.add(visibleAudioFiles.get(i).getAbsolutePath());
                    visibleBoxes.get(i).setChecked(true);
                }
                refreshConfirm.run();
            })).width(84f).height(32f).padLeft(6f);
            fRow.add(textBtn(Core.bundle.get("musicplayer.selectNone"), () -> {
                selectedPaths.clear();
                for (int i = 0; i < visibleBoxes.size; i++) {
                    visibleBoxes.get(i).setChecked(false);
                }
                refreshConfirm.run();
            })).width(84f).height(32f).padLeft(4f);
        }).width(paneW).padBottom(4f).row();

        if (isViewingPlaylist()) {
            dlg.cont.add("[gray]" + Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                    + MusicBar.escapeMarkup(MusicBar.bundleOr("musicplayer.playlist", "Playlist")) + "[]")
                    .width(paneW).left().padBottom(4f).row();
        } else if (isViewingCustomAlbum()) {
            dlg.cont.add("[gray]" + Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                    + MusicBar.escapeMarkup(filterAlbum) + "[]").width(paneW).left().padBottom(4f).row();
        }

        dlg.cont.add(filePane).width(paneW).height(paneH).padBottom(4f).row();

        confirmBtn.clicked(() -> {
            Core.settings.put(CFG_LAST_DIR, curDir[0].getAbsolutePath());
            Seq<arc.files.Fi> picked = new Seq<>();
            for (String p : selectedPaths) {
                picked.add(Core.files.absolute(p));
            }
            dlg.hide();
            importLocalFiles(picked);
        });
        final arc.func.Cons<Boolean> importDirAction = recursive -> {
            Core.settings.put(CFG_LAST_DIR, curDir[0].getAbsolutePath());
            List<File> found = LocalAudioFiles.collectAudioFiles(curDir[0], recursive, 500);
            if (found.isEmpty()) {
                showToast(MusicBar.bundleOr("musicplayer.folderImportEmpty", "No supported audio files found in folder"));
                return;
            }
            Seq<arc.files.Fi> picked = new Seq<>(found.size());
            for (File f : found) {
                picked.add(Core.files.absolute(f.getAbsolutePath()));
            }
            dlg.hide();
            importLocalFiles(picked);
        };
        dlg.buttons.defaults().height(BTN_H).pad(4f);
        dlg.buttons.add(confirmBtn).width(126f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.importFolder", "Import Folder"),
                () -> importDirAction.get(false))).width(124f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.importFolderSub", "+ Subfolders"),
                () -> importDirAction.get(true))).width(124f);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), () -> {
            Core.settings.put(CFG_LAST_DIR, curDir[0].getAbsolutePath());
            dlg.hide();
        })).width(96f);
        dlg.closeOnBack();

        refreshList[0].run();
        dlg.show();
    }

    /** 灰显缺失曲目重新定位单文件选择器（桌面端游戏内浏览器 / 移动端系统单选框） */
    private void localSingleFilePickerDialog(String oldHash, String hintName) {
        if (oldHash == null || oldHash.isEmpty()) return;
        if (mindustry.Vars.mobile) {
            mindustry.ui.FileChooser.FileChooserParams params = new mindustry.ui.FileChooser.FileChooserParams();
            params.open = true;
            params.extensions = LocalAudioFiles.AUDIO_EXTENSIONS;
            params.title = MusicBar.bundleOr("musicplayer.relinkLocal", "Relink Local File");
            params.submitMulti(files -> {
                if (files != null && files.length > 0 && files[0] != null) {
                    final String path = files[0].absolutePath();
                    Core.app.post(() -> finishRelink(oldHash, path));
                }
            });
            return;
        }
        final String CFG_LAST_DIR = "musicplayer.lastDir";
        final BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.relinkLocal", "Relink Local File"));
        dlg.cont.background(Styles.black6);
        dlg.cont.margin(8f);

        final File[] curDir = {
            LocalAudioFiles.resolveInitialDir(
                Core.settings.getString(CFG_LAST_DIR, ""),
                System.getProperty("user.home", "")
            )
        };
        final String[] fileFilter = {""};

        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(640f, Math.max(340f, Core.graphics.getWidth() / scl - 64f));
        float paneH = Math.min(340f, Math.max(180f, Core.graphics.getHeight() / scl * 0.40f));

        if (hintName != null && !hintName.isEmpty()) {
            dlg.cont.add(bundleFormat("musicplayer.relinkHint",
                    "Locate local audio file for: [accent]{0}[]", MusicBar.escapeMarkup(hintName)))
                    .width(paneW).left().padBottom(4f).row();
        }

        final TextField pathField = new TextField(curDir[0].getAbsolutePath());
        final Table listTable = new Table();
        listTable.top().left();
        listTable.defaults().pad(2f).left();
        final ScrollPane filePane = new ScrollPane(listTable, Styles.defaultPane);
        filePane.setScrollingDisabled(true, false);
        filePane.setFadeScrollBars(false);

        final Runnable[] refreshList = new Runnable[1];
        final arc.func.Cons<File> navigateTo = dir -> {
            if (dir == null || !dir.isDirectory()) return;
            curDir[0] = dir;
            Core.settings.put(CFG_LAST_DIR, dir.getAbsolutePath());
            pathField.setText(dir.getAbsolutePath());
            refreshList[0].run();
            filePane.setScrollYForce(0f);
        };

        refreshList[0] = () -> {
            listTable.clearChildren();
            File dir = curDir[0];
            File parent = dir.getParentFile();
            if (parent != null) {
                TextButton upRow = new TextButton("..", Styles.flatt);
                upRow.getLabel().setAlignment(Align.left);
                upRow.clicked(() -> navigateTo.get(parent));
                listTable.table(r -> {
                    r.image(Icon.up).size(18f).color(Pal.accent).padRight(6f);
                    r.add(upRow).growX().height(32f);
                }).growX().row();
            }
            List<File> entries = LocalAudioFiles.listEntries(dir, fileFilter[0]);
            if (entries.isEmpty()) {
                listTable.add(MusicBar.bundleOr("musicplayer.fileEmpty", "No supported audio files in this folder."))
                        .color(Color.gray).pad(10f).left().row();
            } else {
                for (final File entry : entries) {
                    if (entry.isDirectory()) {
                        TextButton dirBtn = new TextButton(MusicBar.escapeMarkup(entry.getName()) + "/", Styles.flatt);
                        dirBtn.getLabel().setWrap(false);
                        dirBtn.getLabel().setEllipsis(true);
                        dirBtn.getLabel().setAlignment(Align.left);
                        dirBtn.getLabelCell().minWidth(0f).growX();
                        dirBtn.clicked(() -> navigateTo.get(entry));
                        listTable.table(r -> {
                            r.image(Icon.folder).size(18f).color(Pal.accent).padRight(6f);
                            r.add(dirBtn).growX().minWidth(0f).height(32f);
                        }).growX().row();
                    } else {
                        final String absPath = entry.getAbsolutePath();
                        TextButton fileBtn = new TextButton(MusicBar.escapeMarkup(entry.getName()), Styles.flatt);
                        fileBtn.getLabel().setWrap(false);
                        fileBtn.getLabel().setEllipsis(true);
                        fileBtn.getLabel().setAlignment(Align.left);
                        fileBtn.getLabelCell().minWidth(0f).growX();
                        fileBtn.clicked(() -> {
                            Core.settings.put(CFG_LAST_DIR, curDir[0].getAbsolutePath());
                            dlg.hide();
                            finishRelink(oldHash, absPath);
                        });
                        arc.scene.ui.Label sizeLbl = new arc.scene.ui.Label(
                                LocalAudioFiles.formatFileSize(entry.length()), Styles.outlineLabel);
                        sizeLbl.setColor(Color.gray);
                        sizeLbl.setAlignment(Align.right);
                        listTable.table(r -> {
                            r.image(Icon.music).size(16f).color(Color.lightGray).padRight(6f);
                            r.add(fileBtn).growX().minWidth(0f).height(32f);
                            r.add(sizeLbl).width(68f).padLeft(8f).right();
                        }).growX().row();
                    }
                }
            }
        };

        dlg.cont.table(pRow -> {
            pRow.add(pathField).growX().height(BTN_H);
            pRow.add(textBtn(MusicBar.bundleOr("musicplayer.fileGo", "Go"), () -> {
                File target = LocalAudioFiles.resolvePathInput(pathField.getText(), curDir[0]);
                if (target != null && target.isDirectory()) {
                    navigateTo.get(target);
                } else if (target != null && target.isFile() && LocalAudioFiles.isSupportedAudioName(target.getName())) {
                    dlg.hide();
                    finishRelink(oldHash, target.getAbsolutePath());
                }
            })).width(72f).height(BTN_H).padLeft(4f);
        }).width(paneW).padBottom(4f).row();

        TextField searchField = new TextField("");
        searchField.setMessageText(MusicBar.bundleOr("musicplayer.fileFilter", "Filter files..."));
        searchField.changed(() -> {
            fileFilter[0] = searchField.getText();
            refreshList[0].run();
        });
        dlg.cont.table(fRow -> {
            fRow.image(Icon.zoom).size(14f).padRight(4f);
            fRow.add(searchField).growX().height(32f);
        }).width(paneW).padBottom(4f).row();

        dlg.cont.add(filePane).width(paneW).height(paneH).padBottom(4f).row();
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        refreshList[0].run();
        dlg.show();
    }

    private void finishRelink(String oldHash, String newAbsPath) {
        MusicTrack relinked = MusicPlayer.relinkLocalTrack(oldHash, newAbsPath);
        if (relinked != null) {
            showToast(bundleFormat("musicplayer.relinkSuccess", "Relinked: {0}", relinked.name));
            rebuildRows();
        } else {
            showToast(MusicBar.bundleOr("musicplayer.relinkFail", "Failed to relink local file"));
        }
    }

    /** 曲目更多操作菜单：下一首播放 / 收藏 / 重命名 / 专辑归属 / 重新定位 / 删除 */
    private void trackActionsDialog(String hash) {
        MusicTrack t = MusicPlayer.trackByHash(hash);
        if (t == null) return;
        boolean avail = MusicPlayer.isTrackAvailableLocally(t);
        boolean fav = MusicPlayer.isFavorite(hash);

        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.trackActions", "Track Actions"));
        dlg.cont.add("[accent]" + MusicBar.escapeMarkup(t.name) + "[]").pad(6f).row();
        dlg.cont.table(menu -> {
            menu.defaults().width(240f).height(40f).pad(3f);
            if (avail) {
                menu.add(textBtn(MusicBar.bundleOr("musicplayer.playNext", "Play Next"), () -> {
                    if (MusicPlayer.playNext(hash)) {
                        showToast(bundleFormat("musicplayer.playNextToast", "Queued next: {0}", t.name));
                    }
                    dlg.hide();
                    rebuildRows();
                })).row();
            }
            menu.add(textBtn(fav ? MusicBar.bundleOr("musicplayer.unfavorite", "Remove Favorite")
                    : MusicBar.bundleOr("musicplayer.favorite", "Add to Favorites"), () -> {
                MusicPlayer.toggleFavorite(hash);
                dlg.hide();
                rebuildRows();
            })).row();
            menu.add(textBtn(MusicBar.bundleOr("musicplayer.renameTrack", "Rename Track"), () -> {
                dlg.hide();
                renameTrackDialog(hash);
            })).row();
            menu.add(textBtn(MusicBar.bundleOr("musicplayer.addToAlbum", "Album"), () -> {
                dlg.hide();
                albumAssignDialog(hash);
            })).row();
            if (t.isLocal()) {
                menu.add(textBtn(MusicBar.bundleOr("musicplayer.relinkLocal", "Relink Local File"), () -> {
                    dlg.hide();
                    localSingleFilePickerDialog(hash, t.name);
                })).row();
            }
            TextButton delBtn = textBtn(MusicBar.bundleOr("musicplayer.delete", "Delete"), () -> {
                dlg.hide();
                removeTrack(hash);
            });
            delBtn.getLabel().setColor(Color.scarlet);
            menu.add(delBtn).row();
        }).pad(6f).row();
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 重命名曲目弹窗 */
    private void renameTrackDialog(String hash) {
        MusicTrack t = MusicPlayer.trackByHash(hash);
        if (t == null) return;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.renameTrack", "Rename Track"));
        TextField field = new TextField(t.name == null ? "" : t.name);
        field.setMessageText(MusicBar.bundleOr("musicplayer.renameTrackHint", "Enter new track name"));
        dlg.cont.add(field).width(360f).height(BTN_H).pad(10f).row();
        dlg.buttons.defaults().height(BTN_H).width(110f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            if (MusicPlayer.renameTrack(hash, field.getText())) {
                dlg.hide();
                rebuildRows();
            }
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 重命名自建专辑弹窗 */
    private void renameAlbumDialog(String oldName) {
        if (oldName == null || MusicPlayer.isSpecialScope(oldName)) return;
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.renameAlbum", "Rename Album"));
        TextField field = new TextField(oldName);
        field.setMessageText(Core.bundle.get("musicplayer.albumName"));
        final arc.scene.ui.Label errLbl = new arc.scene.ui.Label(
                MusicBar.bundleOr("musicplayer.renameAlbumFail", "Name is empty or already exists"), Styles.defaultLabel);
        errLbl.setColor(Color.scarlet);
        errLbl.visible = false;
        field.changed(() -> errLbl.visible = false);
        dlg.cont.add(field).width(360f).height(BTN_H).pad(10f, 10f, 2f, 10f).row();
        dlg.cont.add(errLbl).width(360f).left().padBottom(6f).row();
        dlg.buttons.defaults().height(BTN_H).width(110f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            String next = field.getText().trim();
            if (MusicPlayer.renameAlbum(oldName, next)) {
                if (oldName.equals(filterAlbum)) filterAlbum = next;
                dlg.hide();
                rebuild();
            } else {
                errLbl.visible = true;
            }
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 定时停止 / 睡眠定时器弹窗 */
    private void sleepTimerDialog() {
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.sleepTitle", "Sleep Timer"));
        final arc.scene.ui.Label statusLbl = new arc.scene.ui.Label("", Styles.outlineLabel);
        statusLbl.setColor(Pal.accent);
        statusLbl.update(() -> {
            if (MusicPlayer.isStopAfterCurrent()) {
                statusLbl.setText(MusicBar.bundleOr("musicplayer.sleepStatusAfterCur", "Will stop after current track finishes"));
                statusLbl.setColor(Pal.accent);
            } else {
                long rem = MusicPlayer.sleepTimerRemainingMs();
                if (rem > 0L) {
                    statusLbl.setText(bundleFormat("musicplayer.sleepStatusCountdown",
                            "Stopping in {0}", MusicLibraryUtils.formatRemainingTime(rem)));
                    statusLbl.setColor(Pal.accent);
                } else {
                    statusLbl.setText(MusicBar.bundleOr("musicplayer.sleepStatusOff", "Timer is off"));
                    statusLbl.setColor(Color.lightGray);
                }
            }
        });
        dlg.cont.add(statusLbl).pad(8f).row();

        dlg.cont.table(presets -> {
            presets.defaults().width(116f).height(BTN_H).pad(3f);
            presets.add(textBtn(MusicBar.bundleOr("musicplayer.sleepOff", "Off"), () -> {
                MusicPlayer.clearSleepTimer();
                dlg.hide();
            }));
            presets.add(textBtn(MusicBar.bundleOr("musicplayer.sleepAfterCur", "After Track"), () -> {
                MusicPlayer.setStopAfterCurrent(true);
                showToast(MusicBar.bundleOr("musicplayer.sleepStatusAfterCur", "Will stop after current track finishes"));
                dlg.hide();
            }));
            presets.row();
            int[] mins = {15, 30, 45, 60};
            for (int i = 0; i < mins.length; i++) {
                final int m = mins[i];
                presets.add(textBtn(bundleFormat("musicplayer.sleepMinutes", "{0} min", m), () -> {
                    MusicPlayer.setSleepTimerMinutes(m);
                    showToast(bundleFormat("musicplayer.sleepSetToast", "Sleep timer set: {0} min", m));
                    dlg.hide();
                }));
                if (i == 1) presets.row();
            }
        }).pad(4f).row();

        TextField customMin = new TextField("");
        customMin.setMessageText(MusicBar.bundleOr("musicplayer.sleepCustomHint", "Custom min (1-720)"));
        dlg.cont.table(cRow -> {
            cRow.add(customMin).width(160f).height(BTN_H);
            cRow.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
                try {
                    int m = Integer.parseInt(customMin.getText().trim());
                    if (m > 0) {
                        MusicPlayer.setSleepTimerMinutes(m);
                        showToast(bundleFormat("musicplayer.sleepSetToast", "Sleep timer set: {0} min", Math.min(m, 720)));
                        dlg.hide();
                    }
                } catch (NumberFormatException ignored) {}
            })).width(80f).height(BTN_H).padLeft(4f);
        }).pad(4f).row();

        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 完整同步歌词查看弹窗（高亮当前行，点击任意歌词行可直接跳转播放进度） */
    private void lyricsDialog() {
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.lyricsTitle", "Synced Lyrics"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(540f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));
        MusicTrack cur = MusicPlayer.currentTrack();
        dlg.cont.add("[accent]" + MusicBar.escapeMarkup(cur == null ? MusicBar.bundleOr("musicplayer.none", "(none)") : cur.name) + "[]")
                .width(paneW).left().pad(4f).row();

        final java.util.List<MusicLyrics.Line> lines = MusicPlayer.currentLyrics();
        Table list = new Table();
        list.top().left();
        list.defaults().pad(2f).left();
        final ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        if (lines.isEmpty()) {
            arc.scene.ui.Label empty = new arc.scene.ui.Label(
                    MusicBar.bundleOr("musicplayer.lyricsEmpty",
                            "No .lrc lyrics found for this track. Place a same-name .lrc file next to the local audio file."),
                    Styles.defaultLabel);
            empty.setColor(Color.lightGray);
            empty.setWrap(true);
            list.add(empty).width(paneW - 24f).pad(12f).left().row();
        } else {
            final Seq<arc.scene.ui.Label> labels = new Seq<>(lines.size());
            for (int i = 0; i < lines.size(); i++) {
                final MusicLyrics.Line line = lines.get(i);
                String ts = MusicPlayer.formatTimeSimple(line.timeSec);
                String text = line.text == null || line.text.isEmpty() ? "..." : MusicBar.escapeMarkup(line.text);
                arc.scene.ui.Label lbl = new arc.scene.ui.Label("[gray][[" + ts + "][]  " + text, Styles.outlineLabel);
                lbl.setWrap(true);
                lbl.setColor(Color.lightGray);
                lbl.clicked(() -> {
                    if (MusicBar.canSeekNow()) {
                        MusicPlayer.seek(line.timeSec);
                    }
                });
                labels.add(lbl);
                list.add(lbl).width(paneW - 24f).left().pad(2f, 4f, 2f, 4f).row();
            }
            final int[] lastHi = {-2};
            list.update(() -> {
                int idx = MusicPlayer.currentLyricIndex();
                if (idx == lastHi[0]) return;
                lastHi[0] = idx;
                for (int i = 0; i < labels.size; i++) {
                    labels.get(i).setColor(i == idx ? Pal.accent : Color.lightGray);
                }
                if (idx >= 0 && idx < labels.size && pane.getHeight() > 0f && list.getHeight() > pane.getHeight()) {
                    arc.scene.ui.Label active = labels.get(idx);
                    float topFromListTop = list.getHeight() - (active.y + active.getHeight() * 0.5f);
                    float targetY = Math.max(0f, Math.min(pane.getMaxY(), topFromListTop - pane.getHeight() * 0.45f));
                    pane.setScrollY(targetY);
                }
            });
        }
        dlg.cont.add(pane).width(paneW).height(340f).pad(4f).row();
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), dlg::hide)).width(120f).height(BTN_H);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 联机远端音源控制弹窗：独立远端音量倍率 + 屏蔽/取消屏蔽指定玩家音乐 */
    private void remoteAudioDialog() {
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.remoteAudioTitle", "Multiplayer Remote Audio"));
        float scl = Math.max(0.5f, Scl.scl(1f));
        float paneW = Math.min(540f, Math.max(320f, Core.graphics.getWidth() / scl - 80f));

        // 远端音量独立倍率滑块
        dlg.cont.table(rv -> {
            rv.background(Styles.grayPanel);
            rv.margin(6f);
            rv.add(MusicBar.bundleOr("musicplayer.remoteVolume", "Remote Vol")).left().padRight(8f);
            Slider slider = new Slider(0f, 200f, 1f, false);
            slider.setValue(MusicPlayer.remoteVolume() * 100f);
            final arc.scene.ui.Label valLbl = new arc.scene.ui.Label(pctText(slider.getValue()), Styles.outlineLabel);
            slider.changed(() -> {
                MusicPlayer.setRemoteVolume(slider.getValue() / 100f);
                valLbl.setText(pctText(slider.getValue()));
            });
            rv.add(slider).growX().padRight(8f);
            rv.add(valLbl).width(56f).right();
        }).width(paneW).pad(4f).row();

        final Table list = new Table();
        list.top().left();
        list.defaults().pad(2f).left();
        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            list.clearChildren();
            Seq<String> owners = MusicNetwork.knownRemoteOwners();
            if (owners.size == 0) {
                arc.scene.ui.Label empty = new arc.scene.ui.Label(
                        MusicBar.bundleOr("musicplayer.remoteNoPlayers", "No other players or remote audio sources found."),
                        Styles.defaultLabel);
                empty.setColor(Color.gray);
                list.add(empty).pad(10f).left().row();
                return;
            }
            for (int i = 0; i < owners.size; i++) {
                final String owner = owners.get(i);
                final boolean muted = MusicPlayer.isOwnerMuted(owner);
                boolean playing = MusicNetwork.isOwnerActiveRemote(owner);
                String name = MusicNetwork.ownerDisplayName(owner);
                String track = MusicNetwork.ownerPlayingTrackName(owner);
                Table row = new Table();
                row.background(i % 2 == 0 ? Styles.grayPanel : Styles.grayPanelDark);
                row.margin(4f);
                String status = muted
                        ? "[scarlet]" + MusicBar.bundleOr("musicplayer.mutedShort", "Muted") + "[]"
                        : (playing ? "[accent]" + MusicBar.bundleOr("musicplayer.playing", "Playing") + "[]"
                                   : "[gray]" + MusicBar.bundleOr("musicplayer.remoteIdle", "Idle") + "[]");
                String info = MusicBar.escapeMarkup(name) + "  " + status
                        + (track.isEmpty() ? "" : "  [gray]- " + MusicBar.escapeMarkup(track) + "[]");
                arc.scene.ui.Label lbl = new arc.scene.ui.Label(info, Styles.outlineLabel);
                lbl.setEllipsis(true);
                row.add(lbl).growX().minWidth(0f).left().padRight(6f);
                TextButton btn = textBtn(muted
                        ? MusicBar.bundleOr("musicplayer.unmutePlayer", "Unmute")
                        : MusicBar.bundleOr("musicplayer.mutePlayer", "Mute"), () -> {
                    MusicPlayer.setOwnerMuted(owner, !muted);
                    refresh[0].run();
                });
                if (muted) btn.setColor(Color.scarlet);
                row.add(btn).width(96f).height(BTN_H - 2f);
                list.add(row).width(paneW - 14f).row();
            }
        };
        refresh[0].run();

        ScrollPane pane = new ScrollPane(list, Styles.defaultPane);
        pane.setScrollingDisabled(true, false);
        pane.setFadeScrollBars(false);
        dlg.cont.add(pane).width(paneW).height(240f).pad(4f).row();

        dlg.buttons.defaults().height(BTN_H).pad(4f);
        TextButton clearMutes = textBtn(MusicBar.bundleOr("musicplayer.clearMutes", "Unmute All"), () -> {
            MusicPlayer.clearMutedOwners();
            refresh[0].run();
        });
        dlg.buttons.add(clearMutes).width(126f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), dlg::hide)).width(110f);
        dlg.closeOnBack();
        dlg.show();
    }

    /** 清理音频缓存二次确认弹窗 */
    private void clearCacheConfirm(Runnable onCleared) {
        MusicPlayer.CacheStats st = MusicPlayer.cacheStats();
        if (st.fileCount == 0) {
            showToast(MusicBar.bundleOr("musicplayer.cacheAlreadyEmpty", "Audio cache is already empty"));
            return;
        }
        BaseDialog dlg = new BaseDialog(MusicBar.bundleOr("musicplayer.clearCache", "Clear Cache"));
        dlg.cont.add(bundleFormat("musicplayer.clearCacheConfirm",
                "Clear {0} cached audio files ({1})? Tracks currently playing are preserved.",
                st.fileCount, LocalAudioFiles.formatFileSize(st.totalBytes))).pad(10f).row();
        dlg.buttons.defaults().height(BTN_H).width(110f).pad(4f);
        dlg.buttons.add(textBtn(Core.bundle.get("musicplayer.confirm"), () -> {
            long freed = MusicPlayer.clearCache();
            showToast(bundleFormat("musicplayer.cacheClearedToast",
                    "Cleared cache ({0} freed)", LocalAudioFiles.formatFileSize(freed)));
            if (onCleared != null) onCleared.run();
            dlg.hide();
            rebuildRows();
        }));
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    private void showSourceInput(int type) {
        if (type == MusicTrack.LOCAL) {
            if (!mindustry.Vars.mobile) {
                localFilePickerDialog();
                return;
            }
            // 移动端：唤起系统文件选择框（支持多选；导入完成后弹出信息确认）
            mindustry.ui.FileChooser.FileChooserParams params = new mindustry.ui.FileChooser.FileChooserParams();
            params.open = true;
            params.extensions = LocalAudioFiles.AUDIO_EXTENSIONS;
            params.title = Core.bundle.get("musicplayer.addLocal");
            params.submitMulti(files -> {
                final arc.struct.Seq<arc.files.Fi> picked = new arc.struct.Seq<>(files);
                Core.app.post(() -> importLocalFiles(picked));
            });
            return;
        }
        // URL：文本输入框
        BaseDialog dlg = new BaseDialog(Core.bundle.get("musicplayer.addUrl"));
        TextField field = new TextField();
        field.setMessageText(Core.bundle.get("musicplayer.placeholderUrl"));
        dlg.cont.add(field).growX().pad(10f).row();
        dlg.cont.add(Core.bundle.get("musicplayer.urlHint"));
        dlg.cont.row();
        // 无效输入提示（初始隐藏，输入不合法时显示）
        final arc.scene.ui.Label err = new arc.scene.ui.Label(Core.bundle.get("musicplayer.invalid"), Styles.defaultLabel);
        err.setColor(Color.scarlet);
        err.visible = false;
        dlg.cont.add(err).growX().padTop(2f).row();
        // 当前筛选专辑或播放列表提示：导入后自动归入
        if (isViewingPlaylist()) {
            dlg.cont.add("[gray]" + Core.bundle.get("musicplayer.importToAlbum") + ": [accent]"
                    + MusicBar.escapeMarkup(MusicBar.bundleOr("musicplayer.playlist", "Playlist")) + "[]")
                    .growX().padTop(2f).row();
        } else if (isViewingCustomAlbum()) {
            String safe2 = MusicBar.escapeMarkup(filterAlbum);
            dlg.cont.add("[gray]" + Core.bundle.get("musicplayer.importToAlbum") + ": [accent]" + safe2 + "[]")
                    .growX().padTop(2f).row();
        }
        TextButton okBtn = textBtn(Core.bundle.get("musicplayer.confirm"), null);
        okBtn.clicked(() -> {
            String src = field.getText().trim();
            if (src.isEmpty()) { dlg.hide(); return; }
            String name = null;
            int slash = Math.max(src.lastIndexOf('/'), src.lastIndexOf('\\'));
            if (slash >= 0 && slash < src.length() - 1) {
                name = src.substring(slash + 1);
                int q = name.indexOf('?'); if (q >= 0) name = name.substring(0, q);
                int h = name.indexOf('#'); if (h >= 0) name = name.substring(0, h);
                if (name.length() > MusicPlayer.MAX_TRACK_NAME_LENGTH) name = name.substring(0, MusicPlayer.MAX_TRACK_NAME_LENGTH);
                if (name.isEmpty()) name = null;
            }
            MusicTrack t = MusicPlayer.addTrack(MusicTrack.URL, src, name);
            if (t == null) {
                // 非法来源（无匹配扩展名等）：提示并保持弹窗，不静默关闭
                err.visible = true;
                return;
            }
            autoAddToCurrentAlbum(t);
            dlg.hide();
            rebuild();
        });
        dlg.buttons.defaults().height(BTN_H).width(120f).pad(4f);
        dlg.buttons.add(okBtn);
        dlg.buttons.add(textBtn(MusicBar.bundleOr("musicplayer.cancel", "Cancel"), dlg::hide));
        dlg.closeOnBack();
        dlg.show();
    }

    /** 循环模式按钮文案（3 种：顺序 / 随机 / 单曲循环，缺键回退） */
    private static String loopModeText() {
        try { String v = Core.bundle.get("musicplayer.loopmode." + MusicPlayer.loopMode()); return v != null && !v.contains("??") ? v : ("loop" + MusicPlayer.loopMode()); } catch (Exception e) { return "loop" + MusicPlayer.loopMode(); }
    }

    private static String pctText(float pct) {
        return Math.round(pct) + "%";
    }

    private static String bundleFormat(String key, String fallback, Object... args) {
        try {
            if (Core.bundle != null && Core.bundle.has(key)) return Core.bundle.format(key, args);
        } catch (Exception ignored) {
        }
        String out = fallback;
        for (int i = 0; i < args.length; i++) {
            out = out.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return out;
    }

    /** 曲目时长文本（未知显示占位符，避免各行宽度闪跳）。当前播放曲若正播且声源长度已知，优先用 trackLength()（含声源实时长度），
     *  避免超限大文件（>64MB 探针受限）在列表里一直显示 --:--，而悬浮条已能显示真实时长的不一致。
     *  外部音频下载/分块接收中时显示“下载中/接收中”而非 --:--，便于区分“未知”与“进行中”。 */
    private static String trackTimeText(MusicTrack t) {
        if (t != null) {
            if (MusicNetwork.isDownloading(t.cacheHash)) return MusicBar.bundleOr("musicplayer.downloading", "DL...");
            if (MusicNetwork.isReceiving(t.cacheHash)) {
                int p = MusicNetwork.receiveProgress(t.cacheHash);
                return p >= 0
                        ? bundleFormat("musicplayer.receivingPercent", "Recv {0}%", p)
                        : MusicBar.bundleOr("musicplayer.receiving", "Recv...");
            }
        }
        float len = -1f;
        MusicTrack cur = MusicPlayer.currentTrack();
        if (cur != null && t != null && cur.cacheHash != null && cur.cacheHash.equals(t.cacheHash)) {
            float curLen = MusicPlayer.trackLength();
            if (curLen > 0f) len = curLen;
        }
        // 列表用非阻塞取值：未缓存则后台探测（绝不在此处做文件 I/O / 整文件拷贝）
        if (len <= 0f) len = MusicPlayer.trackLengthCached(t);
        if (len <= 0f) return "--:--";
        int total = (int) len;
        return (total / 60) + ":" + (total % 60 < 10 ? "0" : "") + (total % 60);
    }

    /** 曲目文件大小文本（未知显示占位符），接收中时同步显示进度 */
    private static String trackSizeText(MusicTrack t) {
        if (t != null && MusicNetwork.isReceiving(t.cacheHash)) {
            int p = MusicNetwork.receiveProgress(t.cacheHash);
            return p >= 0 ? p + "%" : "--";
        }
        long size = MusicPlayer.trackSizeCached(t);
        if (size <= 0) return "--";
        if (size > 1048576) return String.format(java.util.Locale.US, "%.1fM", size / 1048576.0);
        if (size > 1024) return String.format(java.util.Locale.US, "%.0fK", size / 1024.0);
        return size + "B";
    }

    /** 曲目信息标签：时长 + 文件大小（导入结果对话框合并成一行展示用） */
    private static String trackInfoLabel(MusicTrack t) {
        String time = trackTimeText(t);
        String size = trackSizeText(t);
        return size.equals("--") ? time : time + "  " + size;
    }
}
