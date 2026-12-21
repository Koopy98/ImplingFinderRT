package com.hablapatabla.implingfinder;

import com.google.gson.Gson;
import com.google.inject.Provides;
import com.hablapatabla.implingfinder.model.ImplingFinderData;
import com.hablapatabla.implingfinder.model.ImplingFinderEnum;
import com.hablapatabla.implingfinder.model.ImplingFinderWorldMapPoint;
import com.hablapatabla.implingfinder.ui.ImplingFinderPanel;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.coords.WorldArea;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.WorldView;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.NpcChanged;
import net.runelite.api.events.NpcDespawned;
import net.runelite.client.Notifier;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.callback.Hooks;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.task.Schedule;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.outline.ModelOutlineRenderer;
import net.runelite.client.ui.overlay.worldmap.WorldMapPointManager;
import net.runelite.client.util.ImageUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.swing.*;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@PluginDescriptor(
        name = "Impling Finder",
        description = "A plugin to crowdsource impling locations",
        tags = {"config", "menu", "impling", "finder", "hunter", "group",
                    "fun", "crowdsource", "crowd", "party", "implingfinder", "impling finder",
                    "clue", "clue scroll", "medium clue", "Impling Finder", "Impling", "Finder"},
        enabledByDefault = true
)
public class ImplingFinderPlugin extends Plugin {
    @Inject
    private ImplingFinderConfig config;

    @Inject
    private ImplingFinderPanel panel;

    @Inject
    private ClientToolbar clientToolbar;

    @Inject
    private Client client;

    @Inject
    private Gson gson;

    @Inject
    private ItemManager itemManager;

    @Inject
    private WorldMapPointManager worldMapPointManager;

    @Inject
    private ImplingFinderWebManager webManager;

    @Inject
    private Notifier notifier;

    @Inject
    private ClientThread clientThread;

    @Inject
    private Hooks hooks;

    @Inject
    private OverlayManager overlayManager;

    @Inject
    private ModelOutlineRenderer modelOutlineRenderer;

    @Inject
    private ImplingFinderHighlightOverlay highlightOverlay;

    @Inject
    private ImplingFinderMinimapOverlay minimapOverlay;

    @Getter(AccessLevel.PACKAGE)
    private NavigationButton button = null;

    // Impling NPCs that have already been processed by handleImplingVisible
    // (spawn notification sent, sighting queued for upload). Only used to
    // stop the same NPC being notified/uploaded twice; the overlays draw
    // from highlightNpcs below instead.
    @Getter(AccessLevel.PACKAGE)
    private final Set<NPC> trackedImplingNpcs = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    // What the highlight and minimap overlays actually draw. Rebuilt from
    // scratch every game tick by scanning every NPC in the scene, instead of
    // being maintained from spawn/despawn events like trackedImplingNpcs.
    // Event-based tracking missed implings that never fired a fresh
    // NpcSpawned (already in the scene when the plugin started, or still in
    // view across a map reload), which left some implings with no highlight
    // at all (Speeddymon, Dec 19 2026, two Nature implings, only one
    // outlined). A full rescan can't miss anything that's actually loaded,
    // and NPCs only move/appear on tick boundaries, so once per tick is as
    // fresh as per-frame scanning would be. Replaced wholesale (never
    // mutated) so the render thread always sees a consistent list.
    @Getter(AccessLevel.PACKAGE)
    private volatile List<NPC> highlightNpcs = Collections.emptyList();

    // Backs the "Hide From Game" config section (issue #3, Speeddymon,
    // Dec 13 2026). The client calls this for every renderable it's about
    // to draw, including NPCs; returning false here is what actually makes
    // a hidden impling type invisible and unclickable, same mechanism the
    // standalone "Entity Hider" plugin uses.
    private final Hooks.RenderableDrawListener drawListener = (renderable, drawingUI) -> {
        if (!(renderable instanceof NPC))
            return true;
        return !shouldHideType(((NPC) renderable).getId());
    };

    @Getter(AccessLevel.PACKAGE)
    private List<ImplingFinderData> implingsToUpload = new ArrayList<>();

    @Setter(AccessLevel.PACKAGE)
    private List<ImplingFinderData> remotelyFetchedImplings = new ArrayList<>();

    public static final int RECENT_IMPLINGS_ID = -1;

    // Fallback Supabase project - a separate, independent project (own quota,
    // own org account) used only for the 5 highest-value types: Magpie,
    // Ninja, Dragon, Lucky, Crystal (see isFallbackCompatible). These 5 are
    // ALWAYS dual-written here on every sighting, not just when the primary
    // write fails - continuous light traffic is what keeps this project's
    // free-tier instance from auto-pausing after 7 days idle, rather than a
    // separate keepalive job. Reads only ever hit this project as a
    // fallback, when the primary Supabase read fails outright.
    public static final String FALLBACK_SUPABASE_ANON_KEY = "sb_publishable_tuMJFjFAs1YfmtD8fM_mJA_bo7WtRPL";
    public static String implingFallbackPostEndpoint = "https://bpumxzxexxhelnahlcfk.supabase.co/rest/v1/implings";
    // Reads call the fetch_implings database function through PostgREST's
    // RPC endpoint (POST, empty JSON body). The old implings_recent view
    // read never worked here (it always returned 401). Same response shape
    // as the main project, limited to the 5 fallback types.
    public static String implingFallbackGetEndpoint = "https://bpumxzxexxhelnahlcfk.supabase.co/rest/v1/rpc/fetch_implings";

    // Supabase endpoint and INSERT-only anon key for dual-write load testing.
    // The anon key has no SELECT policy — it can only INSERT data, meaning
    // nobody can use it to read impling locations from Supabase.
    // Dual-write is controlled by the "Enable Dual Write" config toggle and
    // is OFF by default so existing behaviour is completely unchanged until
    // Hablapatabla explicitly enables it for testing.
    public static final String SUPABASE_ANON_KEY = "sb_publishable_QPK-l1a9QAakMIHPrCDCQQ_sY-quMIT";
    public static String implingSupabasePostEndpoint = "https://zoorgufqkavyngfhucgc.supabase.co/rest/v1/implings";
    // Reads call the fetch_implings database function through PostgREST's
    // RPC endpoint (POST, empty JSON body), replacing the get-implings edge
    // function (Dec 20 2026). Every edge function call is billed as an
    // invocation, including scraper calls that get refused; plain REST/RPC
    // requests are not. fetch_implings applies the same server-side checks
    // (bans, RuneLite-only User-Agent, rate limit, contributor vs 60 second
    // delayed data) and returns the same JSON array get-implings did. An
    // empty array is a valid answer, not an error. Never override the
    // User-Agent on these requests: the backend only serves RuneLite's own.
    public static String implingSupabaseGetEndpoint = "https://zoorgufqkavyngfhucgc.supabase.co/rest/v1/rpc/fetch_implings";

    // Puro-Puro minigame area bounds (OSRS world coordinates).
    // Used to filter Puro-Puro sightings out of the results list when
    // the "Hide Puro-Puro" config option is enabled.
    private static final int PURO_PURO_MIN_X = 2540;
    private static final int PURO_PURO_MAX_X = 2870;
    private static final int PURO_PURO_MIN_Y = 4220;
    private static final int PURO_PURO_MAX_Y = 4380;

    @Provides
    ImplingFinderConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(ImplingFinderConfig.class);
    }

    private Logger logger;
    private BufferedImage icon;
    private BufferedImage mapArrow = null;

    private boolean mapPointSet = false;
    private boolean displayingButton = true;
    private boolean wantSpawnNotifications = false;
    private long lastGetCall = System.currentTimeMillis();

    protected static final String CONFIG_GROUP = "Impling Finder";
    private static final int NPC_UPLOAD_TIME = 20;
    private static final int PANEL_REFRESH_TIME = 1;
    private static final int GET_REQUEST_COOLDOWN_TIME = 2000;



    @Override
    protected void startUp() throws Exception {
        logger = LoggerFactory.getLogger(ImplingFinderPlugin.class);
        loadPluginPanel();
        if (!config.beenOpened())
            panel.showSplash();
        else
            panel.continuePastSplash();

        // wantSpawnNotifications previously only ever got set reactively,
        // inside onConfigChanged, when the "notify on spawn" checkbox was
        // actually toggled. It was never seeded from the saved config
        // value here, so every client launch started with notifications
        // effectively off regardless of what the checkbox said, until the
        // user happened to flip it after the client was already running.
        // That's very likely the real explanation for the "notifications
        // don't fire" reports (Speeddymon, Dec 2026), not anything to do
        // with world hops specifically.
        wantSpawnNotifications = config.implingSpawnNotify();

        hooks.registerRenderableDrawListener(drawListener);
        overlayManager.add(highlightOverlay);
        overlayManager.add(minimapOverlay);
        clientThread.invoke(this::rebuildHighlightNpcs);
    }

    @Override
    protected void shutDown() throws Exception {
        clientToolbar.removeNavigation(button);
        hooks.unregisterRenderableDrawListener(drawListener);
        overlayManager.remove(highlightOverlay);
        overlayManager.remove(minimapOverlay);
        trackedImplingNpcs.clear();
        highlightNpcs = Collections.emptyList();
    }

    private void loadPluginPanel() {
        try {
           icon = ImageUtil.loadImageResource(getClass(), "/icon.png");
        }
        catch (Exception e) {
            logger.error("Couldn't load plugin icon");
            return;
        }
        if (button != null) {
            clientToolbar.removeNavigation(button);
        }

        panel = injector.getInstance(ImplingFinderPanel.class);

        button = NavigationButton.builder().tooltip("Impling Finder").icon(icon).priority(6).panel(panel).build();
        if (displayingButton)
            clientToolbar.addNavigation(button);
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event) {
        if (event.getGroup().equals(CONFIG_GROUP)) {
            switch (event.getKey()) {
                case ImplingFinderConfig.HIDE_BUTTON:
                    if (config.hideButton())
                        clientToolbar.removeNavigation(button);
                    else
                        clientToolbar.addNavigation(button);
                    break;
                case ImplingFinderConfig.IMPLING_SPAWN_NOTIFY:
                    wantSpawnNotifications = config.implingSpawnNotify();
                    break;
                case ImplingFinderConfig.HIDE_PURO_PURO:
                    // Re-apply filtering immediately when the toggle changes,
                    // rather than waiting for the next fetch.
                    updatePanels();
                    break;
            }
        }
    }

    @Subscribe
    public void onNpcSpawned(NpcSpawned npcSpawned) {
        handleImplingVisible(npcSpawned.getNpc());
    }

    // Speeddymon reported (Dec 14 2026) that spawn notifications
    // intermittently don't fire when hopping into a world where an impling
    // already exists, per a theory that this plugin only ever checked
    // NpcSpawned, which can fire before an NPC is identifiable (name/id
    // still unresolved), so a sighting that only becomes identifiable
    // afterward was silently missed - the same case RuneLite's own built-in
    // Implings plugin covers by also checking NpcChanged. Re-running the
    // same handling here closes that gap: if onNpcSpawned bailed out early
    // because the NPC wasn't identifiable yet, this catches it once its
    // composition resolves.
    @Subscribe
    public void onNpcChanged(NpcChanged npcChanged) {
        handleImplingVisible(npcChanged.getNpc());
    }

    @Subscribe
    public void onNpcDespawned(NpcDespawned npcDespawned) {
        trackedImplingNpcs.remove(npcDespawned.getNpc());
    }

    // trackedImplingNpcs is only the "already notified/uploaded" de-dupe set
    // now; drawing comes from highlightNpcs, rebuilt every tick below.
    // It used to be cleared on every LOADING state to stop a frozen outline
    // after a hop (Dec 18 2026), but LOADING also fires on teleports and
    // ordinary map reloads while walking, where NPCs still in view are kept
    // and never fire NpcSpawned again, so clearing there dropped them for
    // good (the Dec 19 2026 missing-highlight report). Clearing only on
    // HOPPING and LOGIN_SCREEN matches what RuneLite's own NPC Indicators
    // plugin and NpcOverlayService do.
    @Subscribe
    public void onGameStateChanged(GameStateChanged gameStateChanged) {
        GameState state = gameStateChanged.getGameState();
        if (state == GameState.HOPPING || state == GameState.LOGIN_SCREEN)
            trackedImplingNpcs.clear();
        if (state != GameState.LOGGED_IN)
            highlightNpcs = Collections.emptyList();
    }

    @Subscribe
    public void onGameTick(GameTick gameTick) {
        rebuildHighlightNpcs();
    }

    // Must run on the client thread (game tick or clientThread.invoke).
    private void rebuildHighlightNpcs() {
        if (client.getGameState() != GameState.LOGGED_IN) {
            highlightNpcs = Collections.emptyList();
            return;
        }
        WorldView wv = client.getTopLevelWorldView();
        if (wv == null) {
            highlightNpcs = Collections.emptyList();
            return;
        }
        List<NPC> found = new ArrayList<>();
        for (NPC npc : wv.npcs()) {
            if (npc == null)
                continue;
            int id = npc.getId();
            if (id == -1 || !isImpling(id))
                continue;
            if (shouldHighlightType(id))
                found.add(npc);
        }
        highlightNpcs = found;
    }

    private void handleImplingVisible(NPC npc) {
        if (npc.getName() == null)
            return;

        if (!isImpling(npc.getId()))
            return;

        // De-dupes by NPC object identity, not id: the same physical NPC
        // firing NpcChanged again (e.g. a later unrelated composition
        // change) must not be re-counted as a brand new sighting, but a
        // second NpcSpawned-then-NpcChanged pair for a genuinely different
        // NPC instance still goes through once.
        if (!trackedImplingNpcs.add(npc))
            return;

        if (wantSpawnNotifications && shouldNotifyForType(npc.getId()))
            notifier.notify("An impling just spawned!");

        ImplingFinderData imp = makeImp(npc);
        logger.error(imp.toString());
        implingsToUpload.add(imp);
    }

    // Looks up the per-type "Notify For" config checkbox for the type this
    // npcId belongs to. findById already treats every jar-colour variant ID
    // as its base type, so a variant spawn (the common case) resolves
    // correctly without needing its own case here. Deliberately independent
    // of the side panel's display selection, see the config class for why.
    private boolean shouldNotifyForType(int npcId) {
        ImplingFinderEnum type = ImplingFinderEnum.findById(npcId);
        if (type == null)
            return false;
        switch (type) {
            case BABY: return config.notifyBaby();
            case YOUNG: return config.notifyYoung();
            case GOURMET: return config.notifyGourmet();
            case EARTH: return config.notifyEarth();
            case ESSENCE: return config.notifyEssence();
            case ECLECTIC: return config.notifyEclectic();
            case NATURE: return config.notifyNature();
            case MAGPIE: return config.notifyMagpie();
            case NINJA: return config.notifyNinja();
            case DRAGON: return config.notifyDragon();
            case LUCKY: return config.notifyLucky();
            case CRYSTAL: return config.notifyCrystal();
            default: return false;
        }
    }

    // Backs the "Hide From Game" config section, checked both by the
    // renderable draw listener (visuals/clicking) above and by
    // shouldHighlightType below (a hidden type never highlights either).
    private boolean shouldHideType(int npcId) {
        ImplingFinderEnum type = ImplingFinderEnum.findById(npcId);
        if (type == null)
            return false;
        switch (type) {
            case BABY: return config.hideBaby();
            case YOUNG: return config.hideYoung();
            case GOURMET: return config.hideGourmet();
            case EARTH: return config.hideEarth();
            case ESSENCE: return config.hideEssence();
            case ECLECTIC: return config.hideEclectic();
            case NATURE: return config.hideNature();
            case MAGPIE: return config.hideMagpie();
            case NINJA: return config.hideNinja();
            case DRAGON: return config.hideDragon();
            case LUCKY: return config.hideLucky();
            case CRYSTAL: return config.hideCrystal();
            default: return false;
        }
    }

    // Backs the "Highlighting" config section. Package-private so
    // ImplingFinderHighlightOverlay (same package) can call it directly
    // rather than duplicating this switch. A hidden type always returns
    // false here regardless of its own highlight checkbox, satisfying
    // Speeddymon's third requirement (hiding a type turns off its highlight
    // automatically) with no extra state.
    boolean shouldHighlightType(int npcId) {
        if (shouldHideType(npcId))
            return false;
        ImplingFinderEnum type = ImplingFinderEnum.findById(npcId);
        if (type == null)
            return false;
        switch (type) {
            case BABY: return config.highlightBaby();
            case YOUNG: return config.highlightYoung();
            case GOURMET: return config.highlightGourmet();
            case EARTH: return config.highlightEarth();
            case ESSENCE: return config.highlightEssence();
            case ECLECTIC: return config.highlightEclectic();
            case NATURE: return config.highlightNature();
            case MAGPIE: return config.highlightMagpie();
            case NINJA: return config.highlightNinja();
            case DRAGON: return config.highlightDragon();
            case LUCKY: return config.highlightLucky();
            case CRYSTAL: return config.highlightCrystal();
            default: return false;
        }
    }

    // Classification now goes strictly by the NPC's real, authoritative ID
    // (via ImplingFinderEnum.findById), never by matching text in its name.
    // The old name-based isImpling(String)/getIdByNameStrict path was
    // silently misclassifying any NPC whose name happened to contain a
    // phrase like "Dragon impling" - using that type's hardcoded ID
    // regardless of what the NPC's real ID actually was. This surfaced
    // badly after a game update introduced an unrelated NPC that collided
    // with this name-matching logic (see the October 2026 false-positive
    // incident across Dragon/Lucky/Crystal/Ninja/Magpie).
    private boolean isImpling(int id) {
        return ImplingFinderEnum.findById(id) != null;
    }

    private ImplingFinderData makeImp(NPC n) {
        int world = client.getWorld();
        WorldArea area = n.getWorldArea();
        WorldPoint point = area.toWorldPoint();
        return ImplingFinderData.builder()
                                    .npcid(n.getId())
                                    .world(world)
                                    .xcoord(point.getX())
                                    .ycoord(point.getY())
                                    .plane(point.getPlane())
                                    .discoveredtime(Instant.now())
                                    .playerName(currentPlayerName())
                                    .build();
        //logger.error("Making Imp:" + n.getName() + " " + datum.toString());
    }

    // Must be called on the client thread (makeImp only runs from
    // NpcSpawned/NpcChanged handlers, which are). Returns null when not
    // logged in or the name isn't available yet. RuneLite often reports
    // names with non-breaking spaces (\u00A0) where a normal space appears
    // in game; OkHttp rejects non-ASCII header values outright, so those
    // become normal spaces and anything else outside printable ASCII is
    // dropped (real OSRS names are only letters, digits, spaces, - and _).
    private String currentPlayerName() {
        Player local = client.getLocalPlayer();
        if (local == null)
            return null;
        String name = local.getName();
        if (name == null)
            return null;
        name = name.replace('\u00A0', ' ');
        StringBuilder clean = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            if (c >= 0x20 && c <= 0x7E)
                clean.append(c);
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? null : result;
    }

    public BufferedImage getWorldMapImage() {
        return ImageUtil.loadImageResource(getClass(), "/icon.png");
    }

    public void addMapPoints(WorldPoint... points) {
        // World map point manipulation and player location lookups must
        // happen on the client thread, not the Swing UI thread that mouse
        // click handlers run on. Calling these directly from the panel's
        // mouseReleased handler silently failed (assertions are normally
        // disabled in production), which is why clicking an impling in the
        // list stopped placing a marker on the world map. See issue #33.
        clientThread.invoke(() -> {
            WorldPoint p = client.getLocalPlayer().getWorldLocation();
            if (p == null)
                return;

            if (mapPointSet) {
                mapPointSet = false;
                worldMapPointManager.removeIf(ImplingFinderWorldMapPoint.class::isInstance);
                return;
            }

            mapPointSet = true;
            worldMapPointManager.removeIf(ImplingFinderWorldMapPoint.class::isInstance);
            for (final WorldPoint point : points) {
                worldMapPointManager.add(new ImplingFinderWorldMapPoint(point, this));
                // Pan the world map to the impling's location so the new
                // marker is actually visible without manual scrolling.
                client.getWorldMap().setWorldMapPositionTarget(point);
            }
        });
    }

    @Schedule(
            period = NPC_UPLOAD_TIME,
            unit = ChronoUnit.SECONDS,
            asynchronous = true
    )
    public void uploadFoundImplings() {
        // List is cleared by webManager after uploading
        if (implingsToUpload.size() > 0)
            webManager.postImplings();
    }

    @Schedule(
            period = PANEL_REFRESH_TIME,
            unit = ChronoUnit.SECONDS,
            asynchronous = true
    )
    public void checkPanelRequest() {
        long currTime = System.currentTimeMillis();
        if (panel.isClearRequested()) {
            remotelyFetchedImplings.clear();
            updatePanels();
            panel.setClearRequested(false);
        }

        // 2 second wait between requests
        if (panel.isFetchRequested() && currTime - lastGetCall >= GET_REQUEST_COOLDOWN_TIME) {
            remotelyFetchedImplings.clear();
            remotelyFetchedImplings = webManager.getData(panel.getSelectedButtons());
            panel.setFetchRequested(false);
            lastGetCall = System.currentTimeMillis();
            updatePanels();
        }
    }

    private boolean isInPuroPuro(ImplingFinderData data) {
        return data.getXcoord() >= PURO_PURO_MIN_X && data.getXcoord() <= PURO_PURO_MAX_X
                && data.getYcoord() >= PURO_PURO_MIN_Y && data.getYcoord() <= PURO_PURO_MAX_Y;
    }

    // Compile-time lookup table mapping each named location to its config
    // getter, built with direct method references (not reflection - plugin
    // hub review specifically disallows reflection). Built once, lazily, on
    // first use rather than in the constructor, since it needs `config` to
    // already be injected.
    private java.util.Map<String, java.util.function.BooleanSupplier> locationConfigLookup;

    private java.util.Map<String, java.util.function.BooleanSupplier> getLocationConfigLookup() {
        if (locationConfigLookup == null) {
            java.util.Map<String, java.util.function.BooleanSupplier> map = new java.util.HashMap<>();
        map.put("Abyssal Area", config::showAbyssalArea);
        map.put("Abyssal Nexus", config::showAbyssalNexus);
        map.put("Agility Pyramid", config::showAgilityPyramid);
        map.put("Air Altar", config::showAirAltar);
        map.put("Al Kharid", config::showAlKharid);
        map.put("Al Kharid Mine", config::showAlKharidMine);
        map.put("Ape Atoll", config::showApeAtoll);
        map.put("Arandar", config::showArandar);
        map.put("Arceuus", config::showArceuus);
        map.put("Ardougne", config::showArdougne);
        map.put("Asgarnia", config::showAsgarnia);
        map.put("Bandit Camp", config::showBanditCamp);
        map.put("Barbarian Outpost", config::showBarbarianOutpost);
        map.put("Barbarian Village", config::showBarbarianVillage);
        map.put("Battlefield", config::showBattlefield);
        map.put("Battlefront", config::showBattlefront);
        map.put("Bedabin Camp", config::showBedabinCamp);
        map.put("Blast Mine", config::showBlastMine);
        map.put("Body Altar", config::showBodyAltar);
        map.put("Brimhaven", config::showBrimhaven);
        map.put("Burgh de Rott", config::showBurghDeRott);
        map.put("Burthorpe", config::showBurthorpe);
        map.put("Canifis", config::showCanifis);
        map.put("Catherby", config::showCatherby);
        map.put("Chaos Altar", config::showChaosAltar);
        map.put("Corsair Cove", config::showCorsairCove);
        map.put("Cosmic Altar", config::showCosmicAltar);
        map.put("Cosmic Entity's Plane", config::showCosmicEntitySPlane);
        map.put("Crabclaw Isle", config::showCrabclawIsle);
        map.put("Crafting Guild", config::showCraftingGuild);
        map.put("Crandor", config::showCrandor);
        map.put("Crash Island", config::showCrashIsland);
        map.put("Dark Altar", config::showDarkAltar);
        map.put("Darkmeyer", config::showDarkmeyer);
        map.put("Death Altar", config::showDeathAltar);
        map.put("Death Plateau", config::showDeathPlateau);
        map.put("Dense Essence Mine", config::showDenseEssenceMine);
        map.put("Desert Plateau", config::showDesertPlateau);
        map.put("Digsite", config::showDigsite);
        map.put("Dorgesh-Kaan", config::showDorgeshKaan);
        map.put("Dragontooth Island", config::showDragontoothIsland);
        map.put("Draynor", config::showDraynor);
        map.put("Draynor Manor", config::showDraynorManor);
        map.put("Drill Sergeant's Training Camp", config::showDrillSergeantSTrainingCamp);
        map.put("Eagles' Peak", config::showEaglesPeak);
        map.put("Earth Altar", config::showEarthAltar);
        map.put("Edgeville", config::showEdgeville);
        map.put("Enchanted Valley", config::showEnchantedValley);
        map.put("Entrana", config::showEntrana);
        map.put("Etceteria", config::showEtceteria);
        map.put("Evil Twin Crane Room", config::showEvilTwinCraneRoom);
        map.put("Exam Centre", config::showExamCentre);
        map.put("Falador", config::showFalador);
        map.put("Falador Farm", config::showFaladorFarm);
        map.put("Farming Guild", config::showFarmingGuild);
        map.put("Feldip Hills", config::showFeldipHills);
        map.put("Fenkenstrain's Castle", config::showFenkenstrainSCastle);
        map.put("Fight Arena", config::showFightArena);
        map.put("Fire Altar", config::showFireAltar);
        map.put("Fisher Realm", config::showFisherRealm);
        map.put("Fishing Guild", config::showFishingGuild);
        map.put("Fishing Platform", config::showFishingPlatform);
        map.put("Fossil Island", config::showFossilIsland);
        map.put("Freaky Forester's Clearing", config::showFreakyForesterSClearing);
        map.put("Fremennik Isles", config::showFremennikIsles);
        map.put("Fremennik Province", config::showFremennikProvince);
        map.put("Frogland", config::showFrogland);
        map.put("Galvek Shipwrecks", config::showGalvekShipwrecks);
        map.put("Gnome Stronghold", config::showGnomeStronghold);
        map.put("Gnome Village", config::showGnomeVillage);
        map.put("God Wars Dungeon", config::showGodWarsDungeon);
        map.put("Gorak's Plane", config::showGorakSPlane);
        map.put("Grand Exchange", config::showGrandExchange);
        map.put("Great Kourend", config::showGreatKourend);
        map.put("Gu'Tanoth", config::showGuTanoth);
        map.put("Gwenith", config::showGwenith);
        map.put("Harmony Island", config::showHarmonyIsland);
        map.put("Hazelmere's Island", config::showHazelmereSIsland);
        map.put("Hosidius", config::showHosidius);
        map.put("Ice Path", config::showIcePath);
        map.put("Iceberg", config::showIceberg);
        map.put("Icyene Graveyard", config::showIcyeneGraveyard);
        map.put("Isafdar", config::showIsafdar);
        map.put("Island of Stone", config::showIslandOfStone);
        map.put("Isle of Souls", config::showIsleOfSouls);
        map.put("Jatizso", config::showJatizso);
        map.put("Jiggig", config::showJiggig);
        map.put("Kandarin", config::showKandarin);
        map.put("Karamja", config::showKaramja);
        map.put("Kebos Lowlands", config::showKebosLowlands);
        map.put("Kebos Swamp", config::showKebosSwamp);
        map.put("Keldagrim", config::showKeldagrim);
        map.put("Kharazi Jungle", config::showKharaziJungle);
        map.put("Kharidian Desert", config::showKharidianDesert);
        map.put("Killerwatt Plane", config::showKillerwattPlane);
        map.put("Kourend Woodland", config::showKourendWoodland);
        map.put("Land's End", config::showLandSEnd);
        map.put("Law Altar", config::showLawAltar);
        map.put("Legends' Guild", config::showLegendsGuild);
        map.put("Lighthouse", config::showLighthouse);
        map.put("Lithkren", config::showLithkren);
        map.put("Lletya", config::showLletya);
        map.put("Lovakengj", config::showLovakengj);
        map.put("Lumbridge", config::showLumbridge);
        map.put("Lumbridge Swamp", config::showLumbridgeSwamp);
        map.put("Lunar Isle", config::showLunarIsle);
        map.put("Marim", config::showMarim);
        map.put("Max Island", config::showMaxIsland);
        map.put("McGrubor's Wood", config::showMcGruborSWood);
        map.put("Meiyerditch", config::showMeiyerditch);
        map.put("Menaphos", config::showMenaphos);
        map.put("Mime's Stage", config::showMimeSStage);
        map.put("Mind Altar", config::showMindAltar);
        map.put("Miscellania", config::showMiscellania);
        map.put("Misthalin", config::showMisthalin);
        map.put("Molch", config::showMolch);
        map.put("Molch Island", config::showMolchIsland);
        map.put("Mor Ul Rek", config::showMorUlRek);
        map.put("Mort'ton", config::showMortTon);
        map.put("Morytania", config::showMorytania);
        map.put("Mos Le'Harmless", config::showMosLeHarmless);
        map.put("Mount Karuulm", config::showMountKaruulm);
        map.put("Mount Quidamortem", config::showMountQuidamortem);
        map.put("Mountain Camp", config::showMountainCamp);
        map.put("Mr. Mordaut's Classroom", config::showMrMordautSClassroom);
        map.put("Mudskipper Point", config::showMudskipperPoint);
        map.put("Mynydd", config::showMynydd);
        map.put("Mysterious Old Man's Maze", config::showMysteriousOldManSMaze);
        map.put("Myths' Guild", config::showMythsGuild);
        map.put("Nardah", config::showNardah);
        map.put("Nature Altar", config::showNatureAltar);
        map.put("Neitiznot", config::showNeitiznot);
        map.put("Northern Tundras", config::showNorthernTundras);
        map.put("Observatory", config::showObservatory);
        map.put("Odd One Out", config::showOddOneOut);
        map.put("Otto's Grotto", config::showOttoSGrotto);
        map.put("Ourania Hunter Area", config::showOuraniaHunterArea);
        map.put("Pirates' Cove", config::showPiratesCove);
        map.put("Piscatoris", config::showPiscatoris);
        map.put("Piscatoris Hunter Area", config::showPiscatorisHunterArea);
        map.put("Player Owned House", config::showPlayerOwnedHouse);
        map.put("Poison Waste", config::showPoisonWaste);
        map.put("Pollnivneach", config::showPollnivneach);
        map.put("Port Khazard", config::showPortKhazard);
        map.put("Port Phasmatys", config::showPortPhasmatys);
        map.put("Port Piscarilius", config::showPortPiscarilius);
        map.put("Port Sarim", config::showPortSarim);
        map.put("Port Tyras", config::showPortTyras);
        map.put("Prifddinas", config::showPrifddinas);
        map.put("Puro Puro", config::showPuroPuro);
        map.put("Quarry", config::showQuarry);
        map.put("Ranging Guild", config::showRangingGuild);
        map.put("Ratcatchers Mansion", config::showRatcatchersMansion);
        map.put("Rellekka", config::showRellekka);
        map.put("Rimmington", config::showRimmington);
        map.put("Ruins of Unkah", config::showRuinsOfUnkah);
        map.put("Rune Essence Mine", config::showRuneEssenceMine);
        map.put("ScapeRune", config::showScapeRune);
        map.put("Sea Spirit Dock", config::showSeaSpiritDock);
        map.put("Seers' Village", config::showSeersVillage);
        map.put("Shayzien", config::showShayzien);
        map.put("Shilo Village", config::showShiloVillage);
        map.put("Ship Yard", config::showShipYard);
        map.put("Silvarea", config::showSilvarea);
        map.put("Sinclair Mansion", config::showSinclairMansion);
        map.put("Slayer Tower", config::showSlayerTower);
        map.put("Slepe", config::showSlepe);
        map.put("Sophanem", config::showSophanem);
        map.put("Soul Altar", config::showSoulAltar);
        map.put("Tai Bwo Wannai", config::showTaiBwoWannai);
        map.put("Taverley", config::showTaverley);
        map.put("The Forsaken Tower", config::showTheForsakenTower);
        map.put("Troll Arena", config::showTrollArena);
        map.put("Troll Stronghold", config::showTrollStronghold);
        map.put("Trollheim", config::showTrollheim);
        map.put("Trollweiss Mountain", config::showTrollweissMountain);
        map.put("Tutorial Island", config::showTutorialIsland);
        map.put("Underwater", config::showUnderwater);
        map.put("Uzer", config::showUzer);
        map.put("Varrock", config::showVarrock);
        map.put("Ver Sinhaza", config::showVerSinhaza);
        map.put("Void Knights' Outpost", config::showVoidKnightsOutpost);
        map.put("Water Altar", config::showWaterAltar);
        map.put("Waterbirth Island", config::showWaterbirthIsland);
        map.put("Weiss", config::showWeiss);
        map.put("Wintertodt Camp", config::showWintertodtCamp);
        map.put("Witchaven", config::showWitchaven);
        map.put("Wizards' Tower", config::showWizardsTower);
        map.put("Woodcutting Guild", config::showWoodcuttingGuild);
        map.put("Wrath Altar", config::showWrathAltar);
        map.put("Yanille", config::showYanille);
        map.put("Zanaris", config::showZanaris);
        map.put("Zul-Andra", config::showZulAndra);
            locationConfigLookup = map;
        }
        return locationConfigLookup;
    }

    /**
     * Looks up whether the given location should be shown, using the
     * pre-built method-reference lookup table above - no reflection.
     */
    private boolean shouldDisplayLocation(ImplingFinderData data) {
        WorldPoint point = new WorldPoint(data.getXcoord(), data.getYcoord(), data.getPlane());
        com.hablapatabla.implingfinder.model.ImplingFinderRegion region =
                com.hablapatabla.implingfinder.model.ImplingFinderRegion.fromRegion(point.getRegionID());

        if (region == null) {
            return config.showUnknownLocation();
        }

        java.util.function.BooleanSupplier supplier = getLocationConfigLookup().get(region.getName());
        // Fail open (show it) if a location somehow isn't in the map, rather
        // than silently hiding implings due to a lookup gap.
        return supplier != null ? supplier.getAsBoolean() : true;
    }

    public void updatePanels() {
        List<ImplingFinderData> toDisplay = remotelyFetchedImplings;

        // Filter out Puro-Puro sightings if the user has the "Hide Puro-Puro"
        // option enabled. This only affects the local display; it does not
        // change what gets uploaded or what other users see.
        if (config.hidePuroPuro()) {
            toDisplay = toDisplay.stream()
                    .filter(data -> !isInPuroPuro(data))
                    .collect(Collectors.toList());
        }

        // Per-location filtering, driven by the ~193 checkboxes under the
        // "Filter Locations" config section. Persists automatically across
        // restarts since it's just regular RuneLite config, no custom
        // state-tracking needed.
        toDisplay = toDisplay.stream()
                .filter(this::shouldDisplayLocation)
                .collect(Collectors.toList());

        Collections.sort(toDisplay, Collections.reverseOrder());
        List<ImplingFinderData> finalList = toDisplay;

        // The player's location is needed by the panel to show compass
        // direction/distance to each impling. Reading it must happen on the
        // client thread (the same requirement that applies to
        // worldMapPointManager in addMapPoints), so it's captured here and
        // handed to the Swing panel as a plain value rather than letting the
        // panel read `client` directly off the Swing thread.
        clientThread.invoke(() -> {
            WorldPoint playerLocation = client.getLocalPlayer() != null
                    ? client.getLocalPlayer().getWorldLocation()
                    : null;
            SwingUtilities.invokeLater(() -> panel.populateNpcs(finalList, playerLocation));
        });
    }
}
