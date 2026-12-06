import { Activity, Camera, Gamepad2, History, LayoutDashboard, LineChart, MessagesSquare, Settings } from "lucide-react";
import type { LucideIcon } from "lucide-react";

export interface NavItem {
  to: string;
  label: string;
  /** Shorter label for the phone's bottom bar. */
  short: string;
  icon: LucideIcon;
  /** Shown in the phone's bottom bar; the rest live under "More". */
  primary: boolean;
}

export const NAV: NavItem[] = [
  { to: "/", label: "Overview", short: "Overview", icon: LayoutDashboard, primary: true },
  { to: "/control", label: "Remote Control", short: "Control", icon: Gamepad2, primary: true },
  { to: "/analytics", label: "Profit Analytics", short: "Profit", icon: LineChart, primary: false },
  { to: "/sessions", label: "Session History", short: "Sessions", icon: History, primary: false },
  { to: "/screenshots", label: "Screenshots", short: "Shots", icon: Camera, primary: true },
  { to: "/chat", label: "Live Chat", short: "Chat", icon: MessagesSquare, primary: true },
  { to: "/activity", label: "Activity Logs", short: "Activity", icon: Activity, primary: false },
  { to: "/settings", label: "Settings", short: "Settings", icon: Settings, primary: false },
];
