package silicon.ui;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.input.KeyCode;
import arc.scene.Element;
import arc.scene.event.ClickListener;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.style.TextureRegionDrawable;
import arc.scene.ui.ButtonGroup;
import arc.scene.ui.ImageButton;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextField;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectIntMap;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import mindustry.game.EventType;
import mindustry.game.EventType.Trigger;
import mindustry.gen.Building;
import mindustry.gen.Icon;
import mindustry.gen.Tex;
import mindustry.type.Category;
import mindustry.ui.Styles;
import mindustry.ui.fragments.PlacementFragment;
import mindustry.world.Block;
import silicon.Silicon;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static mindustry.Vars.*;

/**
 * Adds a search bar to the vanilla block select menu (PlacementFragment).
 * Features:
 * - searches every legal block (same rules as the vanilla menu) across all categories,
 *   matching internal name, display name, multi-keyword AND queries, and polyphone-aware
 *   pinyin (initials / syllable boundaries) ranked by match relevance;
 * - supports keyboard-first workflow: shortcut key (default '/') to focus, Enter to pick
 *   the top match, Escape to clear and unfocus without triggering the pause menu;
 * - remembers recent queries (up to 8) with one-click replay, per-item delete, and clear-all.
 */
public class BlockSearch{
    private static final String resultName = "silicon-search-result";
    private static final String searchRowName = "silicon-block-search";

    //reflected private fields of PlacementFragment
    private static Field blockCatTableF, blockTableF, blockPaneF, togglerF, selectedBlocksF, menuHoverBlockF;
    private static Table lastToggler;
    private static Table lastCategories;

    private static Table searchRow, historyList;
    private static Element historyButton;
    private static ImageButton clearButton;
    private static TextField field;
    private static boolean searching;
    private static Category lastCategory;
    private static final Seq<Block> results = new Seq<>();
    private static final ObjectIntMap<Block> scores = new ObjectIntMap<>();

    //pinyin: BMP char -> plain pinyin, asynchronously preloaded from /pinyin.txt
    private static volatile String[] pinyin;
    private static volatile boolean pinyinLoading;
    private static final ObjectMap<Block, BlockSearchLogic.PinyinEntry> pinyinCache = new ObjectMap<>();
    private static String cachedLocale = "";

    //recent queries, persisted in settings
    private static Seq<String> history = new Seq<>();
    private static boolean historyLoaded;

    private BlockSearch(){
    }

    /** Must be called from the mod's init(). */
    public static void init(){
        try{
            blockCatTableF = PlacementFragment.class.getDeclaredField("blockCatTable");
            blockTableF = PlacementFragment.class.getDeclaredField("blockTable");
            blockPaneF = PlacementFragment.class.getDeclaredField("blockPane");
            togglerF = PlacementFragment.class.getDeclaredField("toggler");
            selectedBlocksF = PlacementFragment.class.getDeclaredField("selectedBlocks");
            menuHoverBlockF = PlacementFragment.class.getDeclaredField("menuHoverBlock");
            for(Field f : new Field[]{blockCatTableF, blockTableF, blockPaneF, togglerF, selectedBlocksF, menuHoverBlockF}){
                f.setAccessible(true);
            }
        }catch(Throwable t){
            Log.err("BlockSearch: unable to access block select internals, block search disabled.", t);
            return;
        }

        if(!headless){
            preloadPinyinAsync();
        }

        //the vanilla fragment rebuilds its whole UI on world load / block unlock — re-inject afterwards
        Events.on(EventType.WorldLoadEvent.class, e -> Core.app.post(() -> Core.app.post(BlockSearch::inject)));
        Events.on(EventType.UnlockEvent.class, e -> {
            if(e.content instanceof Block) Core.app.post(() -> Core.app.post(BlockSearch::inject));
        });

        //self-healing: keeps the search bar alive across fragment rebuilds, handles focus hotkey,
        //and re-applies the filter if a vanilla rebuild overwrote the result grid while searching
        Events.run(Trigger.update, BlockSearch::update);
    }

    static PlacementFragment fragment(){
        if(ui == null || ui.hudfrag == null) return null;
        return ui.hudfrag.blockfrag;
    }

    @SuppressWarnings("unchecked")
    static <T> T getField(Field f, PlacementFragment frag){
        try{
            return (T)f.get(frag);
        }catch(Exception e){
            return null;
        }
    }

    /** Walk parent chain to verify an element is actually visible (not hidden by an ancestor such as PlacementFragment). */
    static boolean isEffectivelyVisible(Element e){
        for(Element cur = e; cur != null; cur = cur.parent){
            if(!cur.visible) return false;
        }
        return true;
    }

    static void update(){
        PlacementFragment frag = fragment();
        if(frag == null) return;

        //after the vanilla fragment is rebuilt (world load, unlock, or our own restore),
        //the old search row is orphaned: it still has a parent, but is no longer in the
        //stage — so check getScene() and re-inject into the fresh UI
        if(searchRow == null || searchRow.getScene() == null){
            inject();
            return;
        }

        //hot-apply the "show search history" setting: show/hide the history button right away
        if(historyButton != null && historyButton.visible != showHistoryEnabled()){
            historyButton.visible = showHistoryEnabled();
            if(!showHistoryEnabled()) closeHistory();
        }

        //global outside-click dismissal: closes history dropdown and releases field focus even when clicking the map/HUD outside PlacementFragment
        if(Core.scene != null
                && ((historyList != null && historyList.visible) || (field != null && Core.scene.getKeyboardFocus() == field))
                && (Core.input.keyTap(KeyCode.mouseLeft) || Core.input.keyTap(KeyCode.mouseRight))){
            arc.math.geom.Vec2 stage = Core.scene.screenToStageCoordinates(
                    arc.util.Tmp.v1.set(Core.input.mouseX(), Core.input.mouseY()));
            Element hit = Core.scene.hit(stage.x, stage.y, true);
            boolean insideSearch = hit != null && (hit.isDescendantOf(searchRow)
                    || (historyList != null && hit.isDescendantOf(historyList)));
            if(!insideSearch){
                closeHistory();
                if(field != null && Core.scene.getKeyboardFocus() == field){
                    Core.scene.setKeyboardFocus(null);
                }
            }
        }

        //shortcut key (default '/') focuses the search input without typing the trigger char into it
        if(state.isGame()
                && Silicon.keyBlockSearch != null
                && Core.input.keyTap(Silicon.keyBlockSearch)
                && Core.scene != null
                && !Core.scene.hasKeyboard()
                && !Core.scene.hasDialog()
                && !(ui != null && ui.chatfrag != null && ui.chatfrag.shown())
                && ui != null && ui.hudfrag != null && ui.hudfrag.shown
                && control != null && control.input != null && !control.input.commandMode
                && field != null
                && field.getScene() != null
                && isEffectivelyVisible(searchRow)){
            Core.app.post(() -> {
                if(field != null && field.getScene() != null && Core.scene != null
                        && ui != null && ui.hudfrag != null && ui.hudfrag.shown
                        && control != null && control.input != null && !control.input.commandMode
                        && isEffectivelyVisible(searchRow)){
                    closeHistory();
                    Core.scene.setKeyboardFocus(field);
                    field.selectAll();
                }
            });
            return;
        }

        //if the player switched categories externally (e.g. category hotkey after losing focus),
        //exit search cleanly instead of fighting the category switch
        if(searching && lastCategory != null && frag.currentCategory != lastCategory){
            exitSearchKeepCurrentGrid();
            return;
        }

        //a blank search box drops any stale result grid; the history list may still be
        //opened explicitly via the history button, so it is not force-closed here
        if(field != null && field.getText().trim().isEmpty()){
            if(searching) restore(); //drop any stale result grid as well
            return;
        }

        //if the vanilla grid clobbered our result grid while searching, re-apply
        if(searching && field != null){
            Table blockTable = getField(blockTableF, frag);
            if(blockTable != null && blockTable.find(resultName) == null){
                applyFilter(field.getText());
            }
        }
    }

    static void inject(){
        PlacementFragment frag = fragment();
        if(frag == null) return;

        Table blockCatTable = getField(blockCatTableF, frag);
        if(blockCatTable == null) return;

        //drop a stale search row if it is still attached to this table
        if(searchRow != null && searchRow.parent != null) searchRow.remove();
        if(blockCatTable.getChildren().size == 3 && searchRowName.equals(blockCatTable.getChildren().first().name)){
            blockCatTable.getChildren().first().remove();
        }
        if(blockCatTable.getChildren().size != 2) return;

        searching = false;
        lastCategory = null;

        //search row: magnifier + text field + clear button + history button,
        //and a collapsible history list below (empty = blank, no layout gap);
        //the panel background (Tex.pane2) and margin match the vanilla block grid so the
        //search bar blends into the original item bar
        searchRow = new Table(Tex.pane2);
        searchRow.name = searchRowName;
        searchRow.top().left().margin(4f);
        searchRow.image(Icon.zoom).padRight(8f);
        field = searchRow.field("", BlockSearch::onChanged).growX().height(38f)
            .name("silicon-search-field").maxTextLength(64).get();
        field.setMessageText(Core.bundle.get("blocksearch.hint"));

        //keyboard-first flow: Enter picks the top result, Escape clears & exits without opening pause menu
        field.addCaptureListener(new InputListener(){
            @Override
            public boolean keyDown(InputEvent event, KeyCode keycode){
                if(keycode == KeyCode.enter){
                    event.stop();
                    //defer to next frame so hasKeyboard() stays true this frame (prevents chat from opening)
                    Core.app.post(() -> {
                        PlacementFragment f = fragment();
                        if(f != null && searching && !results.isEmpty()){
                            select(f, results.first());
                        }
                        if(Core.scene != null && Core.scene.getKeyboardFocus() == field){
                            Core.scene.setKeyboardFocus(null);
                        }
                    });
                    return true;
                }
                if(keycode == KeyCode.escape){
                    event.stop();
                    //defer to next frame so hasKeyboard() stays true this frame (prevents pause menu)
                    Core.app.post(BlockSearch::clearSearch);
                    return true;
                }
                return false;
            }
        });

        clearButton = searchRow.button(Icon.cancel, Styles.clearNonei, BlockSearch::clearSearch)
            .size(38f).padLeft(6f).name("silicon-search-clear").get();
        clearButton.update(() -> clearButton.setDisabled(field == null || field.getText().isEmpty()));

        historyButton = searchRow.button(Icon.downOpen, Styles.clearNonei, BlockSearch::toggleHistory).size(38f).padLeft(4f)
            .name("silicon-search-history").tooltip(Core.bundle.get("blocksearch.history")).get();
        historyButton.visible = showHistoryEnabled(); //hot-applied every frame in update()
        searchRow.row();

        historyList = new Table(Tex.pane2);
        historyList.name = "silicon-search-history-list";
        historyList.top().left();
        historyList.visible = false; //hidden until the history dropdown is opened
        searchRow.add(historyList).colspan(4).growX().padTop(2f);

        //re-parent the vanilla tables so the search bar sits on top of the block grid
        Table blocksSelect = (Table)blockCatTable.getChildren().get(0);
        Table categories = (Table)blockCatTable.getChildren().get(1);
        blockCatTable.clearChildren();
        blockCatTable.add(searchRow).colspan(2).growX().row();
        blockCatTable.add(blocksSelect).fillY().bottom().touchable(Touchable.enabled);
        blockCatTable.add(categories).fillY().bottom().touchable(Touchable.enabled);

        //clicking any vanilla category button while searching cleanly exits search mode
        if(categories != lastCategories){
            lastCategories = categories;
            categories.addCaptureListener(new ClickListener(){
                @Override
                public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button){
                    if(searching){
                        exitSearchForCategorySwitch();
                    }
                    return false; //never swallow — let the category button process the click
                }
            });
        }

        //clicking anywhere outside the search bar releases the field's keyboard focus,
        //so the vanilla block-select hotkeys keep working right after searching
        Table toggler = getField(togglerF, frag);
        if(toggler != null && toggler != lastToggler){
            lastToggler = toggler;
            toggler.addListener(new ClickListener(){
                @Override
                public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button){
                    Element target = Core.scene.hit(event.stageX, event.stageY, true);
                    //clicking outside the search bar closes the history list and releases the field's keyboard focus,
                    //so the vanilla block-select hotkeys keep working right after searching
                    if(target == null || !target.isDescendantOf(searchRow)){
                        closeHistory();
                        if(field != null && Core.scene.getKeyboardFocus() == field){
                            Core.scene.setKeyboardFocus(null);
                        }
                    }
                    return super.touchDown(event, x, y, pointer, button);
                }
            });
        }
    }

    static void onChanged(String text){
        if(text == null || text.trim().isEmpty()){
            restore();
            closeHistory(); //blank search box must not show the history list
        }else{
            closeHistory(); //typing hides the history list
            applyFilter(text);
        }
    }

    static void applyFilter(String text){
        PlacementFragment frag = fragment();
        if(frag == null) return;

        Table blockTable = getField(blockTableF, frag);
        if(blockTable == null) return;

        String q = BlockSearchLogic.normalizeQuery(text);
        String[] tokens = BlockSearchLogic.splitTokens(q);
        if(q.isEmpty() || tokens.length == 0){
            restore();
            return;
        }

        ensureLocaleCache();
        searching = true;
        lastCategory = frag.currentCategory;

        //collect every legal block (same rules as the vanilla menu) whose name/pinyin matches, across all categories
        results.clear();
        scores.clear();
        for(Block block : content.blocks()){
            if(!block.isVisible() || !unlocked(block)) continue;
            int score = BlockSearchLogic.scoreBlock(block.name, block.localizedName, pinyinOf(block), q, tokens);
            if(score > BlockSearchLogic.SCORE_NONE){
                results.add(block);
                scores.put(block, score);
            }
        }
        results.sort((a, b) -> {
            int c = Integer.compare(scores.get(b, 0), scores.get(a, 0));
            if(c != 0) return c;
            c = Integer.compare(a.category.ordinal(), b.category.ordinal());
            if(c != 0) return c;
            c = Boolean.compare(!a.isPlaceable(), !b.isPlaceable());
            if(c != 0) return c;
            return a.localizedName.compareTo(b.localizedName);
        });

        blockTable.clear();
        blockTable.top().margin(5);

        if(results.isEmpty()){
            //tag the empty-state label with resultName so update() won't re-run applyFilter() every frame
            blockTable.add(Core.bundle.get("blocksearch.noresults"))
                .color(Color.lightGray).pad(10f).left().get().name = resultName;
            blockTable.act(0f);
            return;
        }

        int index = 0;
        ButtonGroup<ImageButton> group = new ButtonGroup<>();
        group.setMinCheckCount(0);

        for(Block block : results){
            if(index++ % 4 == 0) blockTable.row();

            ImageButton button = blockTable.button(new TextureRegionDrawable(block.uiIcon), Styles.selecti, () -> select(frag, block))
                .size(46f).group(group).name(resultName).get();
            button.resizeImage(iconMed);

            button.update(() -> { //mirrors the vanilla coloring: gray when unaffordable, dark gray when unplaceable
                Building core = player.core();
                Color color = (state.rules.infiniteResources || (core != null && core.items.has(block.requirements, state.rules.buildCostMultiplier))) && player.isBuilder() ? Color.white : Color.gray;
                button.forEach(elem -> elem.setColor(color));
                button.setChecked(control.input.block == block);
                if(!block.isPlaceable()){
                    button.forEach(elem -> elem.setColor(Color.darkGray));
                }
            });

            button.hovered(() -> setMenuHover(frag, block));
            button.exited(() -> {
                if(getMenuHover(frag) == block) setMenuHover(frag, null);
            });
        }
        if(index < 4){
            for(int i = 0; i < 4 - index; i++) blockTable.add().size(46f);
        }
        blockTable.act(0f);

        //start the result list at the top
        ScrollPane pane = getField(blockPaneF, frag);
        if(pane != null) pane.setScrollYForce(0f);
    }

    /** Clears pinyinCache whenever the active game locale/bundle changes. */
    static void ensureLocaleCache(){
        String loc = Core.settings.getString("locale", "") + "|" + Core.bundle.get("blocksearch.hint", "");
        if(!loc.equals(cachedLocale)){
            cachedLocale = loc;
            pinyinCache.clear();
        }
    }

    /** Returns cached pinyin entry for the block (uses PinyinEntry.EMPTY as negative cache for non-Chinese names). */
    static BlockSearchLogic.PinyinEntry pinyinOf(Block block){
        BlockSearchLogic.PinyinEntry cached = pinyinCache.get(block);
        if(cached != null) return cached;

        String[] table = pinyin;
        if(table == null){
            //async loader hasn't finished yet — don't negative-cache before the table is ready
            if(!pinyinLoading) preloadPinyinAsync();
            return BlockSearchLogic.PinyinEntry.EMPTY;
        }

        BlockSearchLogic.PinyinEntry entry = BlockSearchLogic.buildPinyin(block.localizedName, table);
        pinyinCache.put(block, entry);
        return entry;
    }

    /** Asynchronously preloads /pinyin.txt on a daemon thread so the first keystroke never hitches the UI thread. */
    static void preloadPinyinAsync(){
        if(pinyin != null || pinyinLoading) return;
        pinyinLoading = true;
        Thread loader = new Thread(() -> {
            String[] loaded = new String[0x10000];
            try(InputStream in = BlockSearch.class.getResourceAsStream("/pinyin.txt")){
                if(in == null){
                    Log.warn("BlockSearch: pinyin table not found, pinyin search disabled.");
                }else{
                    loaded = BlockSearchLogic.parsePinyinTable(in);
                }
            }catch(Exception e){
                Log.err("BlockSearch: failed to load pinyin table", e);
            }
            pinyin = loaded;
            pinyinLoading = false;
            //if the user already started typing before preload finished, refresh results with pinyin enabled
            Core.app.post(() -> {
                if(searching && field != null && !field.getText().trim().isEmpty()){
                    pinyinCache.clear();
                    applyFilter(field.getText());
                }
            });
        }, "silicon-pinyin-loader");
        loader.setDaemon(true);
        loader.start();
    }

    /** Same rules as the vanilla menu: the block is unlocked, placeable by the player and valid in this environment. */
    static boolean unlocked(Block block){
        return block.unlockedNowHost() && block.placeablePlayer && block.environmentBuildable() &&
            block.supportsEnv(state.rules.env);
    }

    static void select(PlacementFragment frag, Block block){
        control.input.block = control.input.block == block ? null : block;
        ObjectMap<Category, Block> selected = getField(selectedBlocksF, frag);
        if(selected != null) selected.put(block.category, control.input.block);
        frag.currentCategory = block.category; //after the search clears, the grid opens on this block's category
        // sync lastCategory so update() doesn't misinterpret cross-category picks as external switches when clearOnSelect is false
        lastCategory = block.category;

        //remember the query that led to this pick, so the search can be repeated later
        if(field != null && !field.getText().trim().isEmpty()){
            addHistory(field.getText().trim());
        }

        //only clear the input/results when the player asked for it
        if(clearOnSelectEnabled()){
            clearSearch();
        }
    }

    static void clearSearch(){
        if(field != null) field.setText("");
        closeHistory();
        if(Core.scene != null && Core.scene.getKeyboardFocus() == field){
            Core.scene.setKeyboardFocus(null);
        }
        restore();
    }

    /** Exits search mode when the user clicks a category button; next frame rebuild renders the clicked category. */
    static void exitSearchForCategorySwitch(){
        if(field != null) field.setText("");
        closeHistory();
        if(Core.scene != null && Core.scene.getKeyboardFocus() == field){
            Core.scene.setKeyboardFocus(null);
        }
        restore();
    }

    /** Exits search mode when category was already switched externally without triggering an extra rebuild. */
    static void exitSearchKeepCurrentGrid(){
        searching = false;
        lastCategory = null;
        if(field != null) field.setText("");
        closeHistory();
    }

    /** Restores the vanilla category grid by rebuilding the whole fragment (deferred to the next frame). */
    static void restore(){
        if(!searching) return;
        searching = false;
        lastCategory = null;
        PlacementFragment frag = fragment();
        if(frag == null) return;
        Core.app.post(() -> {
            //if a new search was applied while the rebuild was pending (e.g. a history chip
            //was clicked right away), don't wipe the fresh results
            if(!searching && ui != null && ui.hudfrag != null && ui.hudfrag.blockfrag != null){
                ui.hudfrag.blockfrag.rebuild();
            }
        });
    }

    //---- settings ----
    //whether the recent-search feature is enabled at all
    static boolean showHistoryEnabled(){
        return Core.settings.getBool("blocksearch.showHistory", true);
    }

    //whether picking a block from the results clears the search input
    static boolean clearOnSelectEnabled(){
        return Core.settings.getBool("blocksearch.clearOnSelect", true);
    }

    //---- recent search history (repeat searches) ----

    static Seq<String> history(){
        if(!historyLoaded){
            historyLoaded = true;
            try{
                history = Core.settings.getJson("blocksearch-history", Seq.class, String.class, Seq::new);
            }catch(Exception e){
                history = new Seq<>();
            }
            if(history == null) history = new Seq<>();
        }
        return history;
    }

    static void saveHistory(Seq<String> h){
        try{
            Core.settings.putJson("blocksearch-history", String.class, h);
        }catch(Exception ignored){
        }
    }

    static void addHistory(String q){
        if(!showHistoryEnabled()) return;
        Seq<String> h = history();
        List<String> tmp = new ArrayList<>(h.size + 1);
        for(String s : h) tmp.add(s);
        if(!BlockSearchLogic.addHistoryEntry(tmp, q, BlockSearchLogic.DEFAULT_MAX_HISTORY)) return;
        h.clear();
        for(String s : tmp) h.add(s);
        saveHistory(h);
        //refresh the list if it is currently open
        if(historyList != null && historyList.visible) rebuildHistoryList();
    }

    static void removeHistory(String q){
        Seq<String> h = history();
        List<String> tmp = new ArrayList<>(h.size);
        for(String s : h) tmp.add(s);
        if(!BlockSearchLogic.removeHistoryEntry(tmp, q)) return;
        h.clear();
        for(String s : tmp) h.add(s);
        saveHistory(h);
        if(historyList != null && historyList.visible) rebuildHistoryList();
    }

    public static int historyCount(){
        return history().size;
    }

    public static void clearAllHistory(){
        Seq<String> h = history();
        if(h.isEmpty()) return;
        h.clear();
        saveHistory(h);
        closeHistory();
    }

    static void toggleHistory(){
        if(historyList == null) return;
        if(!showHistoryEnabled()){
            closeHistory();
            return;
        }
        if(historyList.visible){
            closeHistory();
        }else{
            rebuildHistoryList();
        }
    }

    static void closeHistory(){
        if(historyList != null){
            historyList.clearChildren();
            historyList.visible = false; //no black panel strip between the search bar and the block grid
        }
    }

    /** Rebuilds the recent-search dropdown (empty list = empty table = no layout gap). */
    static void rebuildHistoryList(){
        if(historyList == null) return;
        historyList.clearChildren();
        historyList.visible = true; //the dropdown is open now
        historyList.top().left().margin(4f);

        Seq<String> h = history();
        if(h.isEmpty()){
            historyList.add(Core.bundle.get("blocksearch.nohistory")).color(Color.lightGray).pad(6f);
            return;
        }

        for(String q : h){
            String fq = q;
            historyList.table(row -> {
                row.button(fq, Styles.flatBordert, () -> {
                    if(field != null){
                        field.setText(fq);
                        //keep the keyboard on the field so typing can continue right away
                        if(Core.scene != null) Core.scene.setKeyboardFocus(field);
                    }
                    applyFilter(fq); //apply directly — TextField.setText does not fire the change listener
                    closeHistory();
                }).growX().height(32f).padRight(2f);
                row.button(Icon.cancel, Styles.clearNonei, () -> removeHistory(fq))
                    .size(32f).tooltip(Core.bundle.get("blocksearch.removeHistory"));
            }).growX().pad(2f);
            historyList.row();
        }

        historyList.button(Core.bundle.get("blocksearch.clearHistory"), Styles.flatBordert, BlockSearch::clearAllHistory)
            .growX().height(30f).padTop(4f).padLeft(2f).padRight(2f);
    }

    static void setMenuHover(PlacementFragment frag, Block block){
        try{
            menuHoverBlockF.set(frag, block);
        }catch(Exception ignored){
        }
    }

    static Block getMenuHover(PlacementFragment frag){
        return getField(menuHoverBlockF, frag);
    }
}
