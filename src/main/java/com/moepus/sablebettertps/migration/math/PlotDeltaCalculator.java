package com.moepus.sablebettertps.migration.math;

import com.moepus.sablebettertps.api.migration.spi.PlotDelta;
import java.util.Objects;
import net.minecraft.world.level.LevelHeightAccessor;
import org.jetbrains.annotations.Nullable;

/**
 * Computes chunk- and section-aligned {@link PlotDelta} translations between source and destination
 * plots while preserving vertical build headroom across dimensions with different height limits.
 */
public final class PlotDeltaCalculator {
    /**
     * Default number of buffer sections kept above and below a structure before vertical centering
     * is triggered.
     */
    public static final int DEFAULT_VERTICAL_MARGIN_SECTIONS = 2;

    private PlotDeltaCalculator() {}

    /**
     * Outcome of a plot-delta calculation.
     */
    public sealed interface Result permits Result.Success, Result.HeightExceeded {
        default boolean isSuccess() {
            return this instanceof Success;
        }

        default @Nullable PlotDelta deltaOrNull() {
            return this instanceof Success s ? s.delta() : null;
        }

        record Success(PlotDelta delta, int targetMinSection, int targetMaxSection) implements Result {
            public Success {
                Objects.requireNonNull(delta, "delta");
                if (targetMinSection > targetMaxSection) {
                    throw new IllegalArgumentException("targetMinSection > targetMaxSection");
                }
            }
        }

        record HeightExceeded(int requiredSections, int availableSections) implements Result {
            public HeightExceeded {
                if (requiredSections <= availableSections) {
                    throw new IllegalArgumentException("requiredSections must exceed availableSections");
                }
            }
        }
    }

    /**
     * Calculates a plot delta into {@code targetHeight} using {@link #DEFAULT_VERTICAL_MARGIN_SECTIONS}.
     *
     * @param srcPlotX  source plot X index
     * @param srcPlotZ  source plot Z index
     * @param srcMinSec lowest occupied absolute section Y (inclusive)
     * @param srcMaxSec highest occupied absolute section Y (inclusive)
     * @param dstPlotX  destination plot X index
     * @param dstPlotZ  destination plot Z index
     * @param targetHeight destination dimension height accessor
     */
    public static Result calculate(
            int srcPlotX,
            int srcPlotZ,
            int srcMinSec,
            int srcMaxSec,
            int dstPlotX,
            int dstPlotZ,
            LevelHeightAccessor targetHeight
    ) {
        Objects.requireNonNull(targetHeight, "targetHeight");
        int dstMinSec = targetHeight.getMinSection();
        int dstMaxSec = targetHeight.getMaxSection() - 1;
        return calculate(
                srcPlotX,
                srcPlotZ,
                srcMinSec,
                srcMaxSec,
                dstPlotX,
                dstPlotZ,
                dstMinSec,
                dstMaxSec,
                DEFAULT_VERTICAL_MARGIN_SECTIONS
        );
    }

    /**
     * Calculates a chunk- and section-aligned {@link PlotDelta}.
     *
     * <p>Vertical alignment rule:
     * <ul>
     *   <li>If the occupied span {@code srcMaxSec - srcMinSec + 1} exceeds the destination height
     *       {@code dstMaxSec - dstMinSec + 1}, returns {@link Result.HeightExceeded}.</li>
     *   <li>If {@code [srcMinSec, srcMaxSec]} lies within {@code [dstMinSec + margin, dstMaxSec - margin]},
     *       vertical offset is zero ({@code deltaSectionY = 0}).</li>
     *   <li>Otherwise, centers the structure vertically at
     *       {@code dstMinSec + (dstSections - span) / 2}.</li>
     * </ul>
     *
     * @param srcPlotX       source plot X index
     * @param srcPlotZ       source plot Z index
     * @param srcMinSec      lowest occupied absolute section Y (inclusive)
     * @param srcMaxSec      highest occupied absolute section Y (inclusive)
     * @param dstPlotX       destination plot X index
     * @param dstPlotZ       destination plot Z index
     * @param dstMinSec      destination dimension minimum section Y (inclusive)
     * @param dstMaxSec      destination dimension maximum section Y (inclusive)
     * @param marginSections non-negative buffer sections from destination floor and ceiling
     */
    public static Result calculate(
            int srcPlotX,
            int srcPlotZ,
            int srcMinSec,
            int srcMaxSec,
            int dstPlotX,
            int dstPlotZ,
            int dstMinSec,
            int dstMaxSec,
            int marginSections
    ) {
        if (srcMinSec > srcMaxSec) {
            throw new IllegalArgumentException("srcMinSec (" + srcMinSec + ") > srcMaxSec (" + srcMaxSec + ")");
        }
        if (dstMinSec > dstMaxSec) {
            throw new IllegalArgumentException("dstMinSec (" + dstMinSec + ") > dstMaxSec (" + dstMaxSec + ")");
        }
        if (marginSections < 0) {
            throw new IllegalArgumentException("marginSections must be non-negative: " + marginSections);
        }

        int span = Math.addExact(Math.subtractExact(srcMaxSec, srcMinSec), 1);
        int dstSections = Math.addExact(Math.subtractExact(dstMaxSec, dstMinSec), 1);
        if (span > dstSections) {
            return new Result.HeightExceeded(span, dstSections);
        }

        int deltaPlotX = Math.subtractExact(dstPlotX, srcPlotX);
        int deltaPlotZ = Math.subtractExact(dstPlotZ, srcPlotZ);

        int safeMin = dstMinSec + marginSections;
        int safeMax = dstMaxSec - marginSections;
        int deltaSectionY;
        int targetMinSec;
        if (safeMin <= safeMax && srcMinSec >= safeMin && srcMaxSec <= safeMax) {
            deltaSectionY = 0;
            targetMinSec = srcMinSec;
        } else {
            targetMinSec = dstMinSec + (dstSections - span) / 2;
            deltaSectionY = Math.subtractExact(targetMinSec, srcMinSec);
        }
        int targetMaxSec = targetMinSec + span - 1;

        PlotDelta delta = (deltaPlotX == 0 && deltaSectionY == 0 && deltaPlotZ == 0)
                ? PlotDelta.ZERO
                : new PlotDelta(deltaPlotX, deltaSectionY, deltaPlotZ);
        return new Result.Success(delta, targetMinSec, targetMaxSec);
    }
}
