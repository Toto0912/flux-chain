import { useSyncExternalStore } from "react";
import { siteConfig } from "./site";

function subscribe(notify: () => void) {
  window.addEventListener("configUpdated", notify);
  return () => window.removeEventListener("configUpdated", notify);
}

export function useSiteName() {
  return useSyncExternalStore(subscribe, () => siteConfig.name, () => siteConfig.name);
}
