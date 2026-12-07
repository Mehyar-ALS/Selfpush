"use strict";

const form = document.querySelector("#delivery-form");
const endpointInput = document.querySelector("#endpoint");
const status = document.querySelector("#delivery-status");
const sendButton = form.querySelector("button");

document.querySelector("#relay-origin").textContent = window.location.origin;

form.addEventListener("submit", async (event) => {
  event.preventDefault();

  let endpoint;
  try {
    endpoint = new URL(endpointInput.value.trim());
  } catch {
    status.textContent = "Enter the complete HTTPS push endpoint from the app.";
    return;
  }
  if (endpoint.protocol !== "https:" || endpoint.username || endpoint.password || endpoint.hash) {
    status.textContent = "Use an HTTPS endpoint without embedded credentials or a fragment.";
    return;
  }

  sendButton.disabled = true;
  status.textContent = "Sending test push...";
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 15000);

  try {
    const response = await fetch(endpoint.href, {
      method: "POST",
      headers: { "Content-Type": "text/plain;charset=UTF-8" },
      body: JSON.stringify({ item_id: form.dataset.itemId }),
      credentials: "omit",
      redirect: "error",
      referrerPolicy: "no-referrer",
      signal: controller.signal,
    });
    status.textContent = response.ok
      ? "The distributor accepted the push. Check the phone notification and reopen the app."
      : `The distributor returned HTTP ${response.status}. Check the endpoint and distributor settings.`;
  } catch {
    status.textContent = "Could not confirm the push (network, timeout, or browser access). It may still have been sent.";
  } finally {
    clearTimeout(timeout);
    sendButton.disabled = false;
  }
});
