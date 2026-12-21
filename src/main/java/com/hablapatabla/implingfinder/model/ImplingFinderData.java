package com.hablapatabla.implingfinder.model;

import com.google.gson.annotations.SerializedName;
import lombok.Builder;
import lombok.Getter;
import lombok.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;

@Value
@Builder
public class ImplingFinderData implements Comparable {
    @Getter
    @SerializedName("npcid")
    private int npcid;

    @Getter
    @SerializedName("world")
    private int world;

    @Getter
    @SerializedName("xcoord")
    private int xcoord;

    @Getter
    @SerializedName("ycoord")
    private int ycoord;

    @Getter
    @SerializedName("plane")
    private int plane;

    @Getter
    @SerializedName("discoveredtime")
    private Instant discoveredtime;

    // Logged-in player's name at the moment this impling was spotted (null
    // if unknown). Sent only as the private x-player-name request header,
    // never in the JSON body: transient fields are skipped by Gson, and the
    // implings table has no such column, so serializing it would make every
    // insert fail. Captured at spot time on the client thread rather than
    // at upload time, so an account switch mid-batch still tags each
    // sighting with the right name (Dec 20 2026 plugin update spec).
    @Getter
    private transient String playerName;

    private static Logger logger = LoggerFactory.getLogger(ImplingFinderData.class);

    @Override
    public String toString() {
        return "" + npcid + "  " + world + "  " + xcoord + "  " + ycoord + "  " + plane + "  " + discoveredtime.toString();
    }

    @Override
    public int compareTo(Object o) {
        ImplingFinderData other = (ImplingFinderData) o;
        return this.discoveredtime.compareTo(other.getDiscoveredtime());
    }
}
