import { twMerge } from "tailwind-merge";

/** Joins class names; where two set the same thing (w-full, then w-auto), the later one wins. */
export function cn(...parts: Array<string | false | null | undefined>): string {
  return twMerge(parts.filter(Boolean).join(" "));
}
