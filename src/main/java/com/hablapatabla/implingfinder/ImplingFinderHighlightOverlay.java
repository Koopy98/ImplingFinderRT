package com.hablapatabla.implingfinder;

import net.runelite.api.Client;
import net.runelite.api.NPC;
import net.runelite.api.Perspective;
import net.runelite.api.Point;
import net.runelite.api.coords.LocalPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;
import net.runelite.client.ui.overlay.outline.ModelOutlineRenderer;
import net.runelite.client.util.Text;

import javax.inject.Inject;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Polygon;

// Draws the in-game highlight requested in issue #3 (Speeddymon, Dec 13
// 2026): an outline or ground tile marker on whichever impling types have
// highlighting enabled in config, in one shared color/style for all of
// them, plus an optional name label above each one (Dec 19 2026 request,
// so types can be told apart when they all share one color). Draws from
// plugin.getHighlightNpcs(), which is rebuilt every game tick from a full
// scene scan. Registered with OverlayManager in ImplingFinderPlugin.startUp(),
// removed in shutDown().
public class ImplingFinderHighlightOverlay extends Overlay {
    @Inject
    private ImplingFinderPlugin plugin;

    @Inject
    private ImplingFinderConfig config;

    @Inject
    private Client client;

    @Inject
    private ModelOutlineRenderer modelOutlineRenderer;

    @Inject
    public ImplingFinderHighlightOverlay() {
        setPosition(OverlayPosition.DYNAMIC);
        setLayer(OverlayLayer.ABOVE_SCENE);
    }

    @Override
    public Dimension render(Graphics2D graphics) {
        Color color = config.highlightColor();
        boolean useTile = config.highlightStyle() == ImplingFinderConfig.HighlightStyle.TILE;
        boolean showName = config.highlightShowName();

        for (NPC npc : plugin.getHighlightNpcs()) {
            if (npc == null || npc.getId() == -1)
                continue;

            // Re-checked every frame so unticking a type (or hiding it)
            // takes effect immediately rather than on the next tick.
            if (!plugin.shouldHighlightType(npc.getId()))
                continue;

            if (useTile) {
                LocalPoint lp = npc.getLocalLocation();
                if (lp != null) {
                    Polygon poly = Perspective.getCanvasTilePoly(client, lp);
                    if (poly != null)
                        OverlayUtil.renderPolygon(graphics, poly, color);
                }
            } else {
                modelOutlineRenderer.drawOutline(npc, 2, color, 4);
            }

            if (showName && npc.getName() != null) {
                String name = Text.removeTags(npc.getName());
                Point textLoc = npc.getCanvasTextLocation(graphics, name, npc.getLogicalHeight() + 40);
                if (textLoc != null)
                    OverlayUtil.renderTextLocation(graphics, textLoc, name, color);
            }
        }

        return null;
    }
}
