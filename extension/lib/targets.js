// The To menu: all devices, or one of the account's other devices.

import { client } from "./api.js";
import { lastTarget, TARGET_DEVICES } from "./connection.js";

/** Replaces the menu's devices with [devices] and picks [want], or "all" when it is gone. */
function show(select, devices, want) {
  for (const option of [...select.options]) {
    if (option.value !== "all") option.remove();
  }
  for (const device of devices) select.add(new Option(device.name, device.id));
  select.value = devices.some((d) => d.id === want) ? want : "all";
}

/**
 * Adds the account's other devices to [select] and picks the last choice.
 * The devices the server listed last time show at once, so the last choice is
 * picked before the server answers; the server's answer then replaces them,
 * keeping any choice made meanwhile.
 * Throws the ApiError when the credential no longer works; any other failure
 * leaves the devices from last time, or only "All devices", which still works.
 */
export async function fillTargets(ext, c, select, fetchImpl) {
  const chosen = await lastTarget(ext);
  const saved = (await ext.storage.local.get(TARGET_DEVICES))[TARGET_DEVICES];
  if (Array.isArray(saved)) show(select, saved, chosen);
  try {
    const devices = (await client(c.server, c.token, fetchImpl).devices())
      .filter((d) => !d.current)
      .map(({ id, name }) => ({ id, name }))
      .sort((a, b) => a.name.localeCompare(b.name));
    show(select, devices, Array.isArray(saved) ? select.value : chosen);
    await ext.storage.local.set({ [TARGET_DEVICES]: devices });
  } catch (error) {
    if (error.disconnected) throw error;
  }
}

/** "all your devices", or the chosen device's name. */
export const targetName = (select) => (select.value === "all" ? "all your devices" : select.selectedOptions[0].text);
