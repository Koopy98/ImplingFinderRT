package com.hablapatabla.implingfinder;

import net.runelite.api.Client;
import net.runelite.api.NPC;
import net.runelite.api.Perspective;
import net.runelite.api.coords.LocalPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;
import net.runelite.client.ui.overlay.outline.ModelOutlineRenderer;

import javax.inject.Inject;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Polygon;

// Draws the in-game highlight requested in issue #3 (Speeddymon, Dec 13
// 2026): an outline or ground tile marker on whichever impling types have
// highlighting enabled in config, in one shared color/style for all of
// them (see ImplingFinderConfig.HighlightStyle for why it's global rather
// than per-type in this first version). Registered with OverlayManager in
// ImplingFinderPlugin.startUp(), removed in shutDown().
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

        for (NPC npc : plugin.getTrackedImplingNpcs()) {
            if (npc == null || npc.getId() == -1)
                continue;

            if (!plugin.shouldHighlightType(npc.getId()))
                continue;

            if (useTile) {
                LocalPoint lp = npc.getLocalLocation();
                if (lp == null)
                    continue;
                Polygon poly = Perspective.getCanvasTilePoly(client, lp);
                if (poly != null)
                    OverlayUtil.renderPolygon(graphics, poly, color);
            } else {
                modelOutlineRenderer.drawOutline(npc, 2, color, 4);
            }
        }

        return null;
    }
}
