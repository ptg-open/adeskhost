import RFB from "./novnc/core/rfb.js";

const form = document.getElementById("connect");
const username = document.getElementById("username");
const status = document.getElementById("status");
const controls = document.getElementById("controls");
const desktop = document.getElementById("desktop");
const keyboard = document.getElementById("keyboard");
const keyboardField = document.getElementById("keyboard-field");
const keyboardInput = document.getElementById("keyboard-input");
let viewer = null;

form.addEventListener("submit", event => {
    event.preventDefault();
    if (viewer) return;

    const name = username.value.trim();
    if (!name || new TextEncoder().encode(name).length > 128) {
        status.textContent = "Enter a username of up to 128 UTF-8 bytes.";
        return;
    }

    form.hidden = true;
    controls.hidden = false;
    keyboard.disabled = true;
    username.value = name;
    status.textContent = "Waiting for approval and desktop startup on the host phone…";

    const socketUrl = new URL("/vnc/ws", window.location.href);
    socketUrl.protocol = "wss:";
    const rfb = new RFB(desktop, socketUrl.href, {
        credentials: { username: name, password: "" },
    });
    viewer = rfb;
    rfb.scaleViewport = true;
    let failure = "";

    rfb.addEventListener("connect", () => {
        desktop.hidden = false;
        keyboard.disabled = false;
        status.textContent = "Connected";
        rfb.focus();
    });
    rfb.addEventListener("securityfailure", event => {
        const reason = event.detail.reason;
        failure = typeof reason === "string" && reason.length > 0 ? reason : "The host refused the connection.";
        status.textContent = failure;
    });
    rfb.addEventListener("disconnect", event => {
        viewer = null;
        form.hidden = false;
        controls.hidden = true;
        desktop.hidden = true;
        keyboardField.hidden = true;
        keyboard.setAttribute("aria-expanded", "false");
        keyboardInput.value = "";
        status.textContent = failure || (event.detail.clean ? "Disconnected" : "Connection closed. Check the host.");
        username.focus();
    });
});

document.getElementById("disconnect").addEventListener("click", () => viewer?.disconnect());

keyboard.addEventListener("click", () => {
    keyboardField.hidden = !keyboardField.hidden;
    keyboard.setAttribute("aria-expanded", String(!keyboardField.hidden));
    if (!keyboardField.hidden) keyboardInput.focus();
    else viewer?.focus();
});

function sendText() {
    for (const character of keyboardInput.value) {
        const code = character.codePointAt(0);
        const keysym = code <= 0xff ? code : (0x01000000 | code);
        viewer?.sendKey(keysym);
    }
    keyboardInput.value = "";
}

keyboardInput.addEventListener("input", event => {
    if (!event.isComposing) sendText();
});
keyboardInput.addEventListener("compositionend", sendText);
keyboardInput.addEventListener("beforeinput", event => {
    if (event.inputType === "deleteContentBackward" && !event.isComposing) {
        event.preventDefault();
        viewer?.sendKey(0xff08);
    }
});

username.disabled = false;
document.getElementById("connect-button").disabled = false;
status.textContent = "Enter a username to connect.";
