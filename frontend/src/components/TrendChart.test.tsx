import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { TrendChart } from "./TrendChart";

describe("TrendChart", () => {
  it("keeps fractional capacity ticks distinct without changing percentage labels", () => {
    const { container, rerender } = render(<TrendChart points={[]} startAt={0} endAt={60_000}
      gapThresholdMillis={15_000} range="days" color="#2563eb" maxValue={2} unit=" GB" />);
    const ticks = () => Array.from(container.querySelectorAll("svg > g > text"), (node) => node.textContent);
    expect(ticks()).toEqual(["0 GB", "0.5 GB", "1 GB", "1.5 GB", "2 GB"]);
    rerender(<TrendChart points={[]} startAt={0} endAt={60_000}
      gapThresholdMillis={15_000} range="60s" color="#2563eb" />);
    expect(ticks()).toEqual(["0%", "25%", "50%", "75%", "100%"]);
  });

  it("uses the complete time range and splits missing intervals", () => {
    const { container } = render(
      <TrendChart
        points={[
          { timestamp: 1_000, value: 20 },
          { timestamp: 6_000, value: 30 },
          { timestamp: 40_000, value: 40 },
        ]}
        startAt={0}
        endAt={60_000}
        gapThresholdMillis={15_000}
        range="60s"
        color="#2563eb"
      />,
    );

    expect(container.querySelectorAll("[data-trend-segment]")).toHaveLength(2);
    expect(screen.getByText(new Date(0).toTimeString().slice(0, 8))).toBeInTheDocument();
    expect(screen.getByText(new Date(60_000).toTimeString().slice(0, 8))).toBeInTheDocument();
  });

  it("shows a circular marker for the nearest real sample", () => {
    render(
      <TrendChart
        points={[{ timestamp: 1_000, value: 20 }, { timestamp: 6_000, value: 30 }]}
        startAt={0}
        endAt={10_000}
        gapThresholdMillis={15_000}
        range="60s"
        color="#2563eb"
      />,
    );

    fireEvent.mouseMove(screen.getByRole("img"), { clientX: 400, clientY: 100 });
    expect(screen.getByTestId("trend-hover-dot")).toHaveAttribute("r", "5");
  });
});
