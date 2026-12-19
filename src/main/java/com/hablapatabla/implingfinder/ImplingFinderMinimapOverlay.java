package com.hablapatabla.implingfinder;

import net.runelite.api.NPC;
import net.runelite.api.Point;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayUtil;
import net.runelite.client.util.Text;

import javax.inject.Inject;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;

// Minimap dot (and optional name) for every highlighted impling type,
// requested by Speeddymon Dec 19 2026 for when the player is watching the
// minimap rather than the game scene, e.g. while click-navigating. Off by
// default, with its own "Show on minimap" toggle independent of the
// in-game outline/tile. Uses the same per-tick highlightNpcs list as
// ImplingFinderHighlightOverlay, so both always agree on what's highlighted.
public class ImplingFinderMinimapOverlay extends Overlay {
    @Inject
    private ImplingFinderPlugin plugin;

    @Inject
    private ImplingFinderConfig config;

    @Inject
    public ImplingFinderMinimapOverlay() {
        setPosition(OverlayPosition.DYNAMIC);
        setLayer(OverlayLayer.ABOVE_WIDGETS);
    }

    @Override
    public Dimension render(Graphics2D graphics) {
        if (!config.highlightShowOnMinimap())
            return null;

        Color color = config.highlightColor();
        boolean showName = config.highlightShowNameOnMinimap();

        for (NPC npc : plugin.getHighlightNpcs()) {
            if (npc == null || npc.getId() == -1)
                continue;
            if (!plugin.shouldHighlightType(npc.getId()))
                continue;

            Point minimapLocation = npc.getMinimapLocation();
            if (minimapLocation == null)
                continue;

            OverlayUtil.renderMinimapLocation(graphics, minimapLocation, color);

            if (showName && npc.getName() != null) {
                String name = Text.removeTags(npc.getName());
                OverlayUtil.renderTextLocation(graphics, minimapLocation, name, color);
            }
        }

        return null;
    }
}
