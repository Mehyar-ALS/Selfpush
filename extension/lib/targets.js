// The To menu: all devices, or one of the account's other devices.

import { client } from "./api.js";
import { lastTarget } from "./connection.js";

/**
 * Adds the account's other devices to [select] and picks the last choice.
 * Throws the ApiError when the credential no longer works; any other failure
 * leaves only "All devices", which still works.
 */
export async function fillTargets(ext, c, select) {
  const chosen = await lastTarget(ext);
  try {
    const devices = await client(c.server, c.token).devices();
    for (const device of devices.filter((d) => !d.current).sort((a, b) => a.name.localeCompare(b.name))) {
      select.add(new Option(device.name, device.id));
    }
  } catch (error) {
    if (error.disconnected) throw error;
  }
  select.value = [...select.options].some((o) => o.value === chosen) ? chosen : "all";
}

/** "all your devices", or the chosen device's name. */
export const targetName = (select) => (select.value === "all" ? "all your devices" : select.selectedOptions[0].text);
