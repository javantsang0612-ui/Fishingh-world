/**
 * Chart colours. The order is fixed and a series keeps its colour wherever it appears, so "money"
 * is the same green on every page. The set is validated for colour-blind separation on the card
 * surface (docs: dataviz validator, dark mode, surface #111417).
 */
export const SERIES = {
  money: "#00a888",
  tokens: "#e76624",
  combined: "#338ced",
  fish: "#d28e05",
  other: "#e24d8b",
} as const;

export const CHART = {
  grid: "#20262b",
  axis: "#2d353c",
  tick: "#6c757d",
  cursor: "#6c757d",
  surface: "#111417",
} as const;

export interface SeriesDef {
  /** The field of each data point this series reads. */
  key: string;
  label: string;
  color: string;
}
