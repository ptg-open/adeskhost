import RFB from "./novnc/core/rfb.js";

const form = document.getElementById("connect");
const username = document.getElementById("username");
const status = document.getElementById("status");
const controls = document.getElementById("controls");
const desktop = document.getElementById("desktop");
const desktopScroll = document.getElementById("desktop-scroll");
const desktopContent = document.getElementById("desktop-content");
const pan = document.getElementById("pan");
const panSurface = document.getElementById("pan-surface");
const zoomOut = document.getElementById("zoom-out");
const zoomIn = document.getElementById("zoom-in");
const zoomFit = document.getElementById("zoom-fit");
const zoomLevel = document.getElementById("zoom-level");
const keyboard = document.getElementById("keyboard");
const keyboardField = document.getElementById("keyboard-field");
const keyboardInput = document.getElementById("keyboard-input");
let viewer = null;
const FIT = 100;
const MAX_ZOOM = 300;
const ZOOM_STEP = 25;
let zoom = FIT;
let drag = null;

function updateViewControls() {
    const connected = !desktop.hidden;
    pan.disabled = !connected || zoom === FIT;
    zoomOut.disabled = !connected || zoom === FIT;
    zoomIn.disabled = !connected || zoom === MAX_ZOOM;
    zoomFit.disabled = !connected;
    zoomLevel.value = zoom + "%";
}

function setPan(active) {
    if (!active && drag) {
        if (panSurface.hasPointerCapture(drag.id)) panSurface.releasePointerCapture(drag.id);
        drag = null;
    }
    panSurface.hidden = !active;
    pan.setAttribute("aria-pressed", String(active));
    if (active) panSurface.focus({ preventScroll: true });
}

function setZoom(next) {
    const ratio = next / zoom;
    const halfWidth = desktopScroll.clientWidth / 2;
    const halfHeight = desktopScroll.clientHeight / 2;
    const left = (desktopScroll.scrollLeft + halfWidth) * ratio - halfWidth;
    const top = (desktopScroll.scrollTop + halfHeight) * ratio - halfHeight;
    zoom = next;
    desktopContent.style.setProperty("--desktop-scale", zoom + "%");
    if (zoom === FIT) {
        setPan(false);
        desktopScroll.scrollTo(0, 0);
    } else {
        desktopScroll.scrollTo(left, top);
    }
    updateViewControls();
}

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
    const rfb = new RFB(desktopContent, socketUrl.href, {
        credentials: { username: name, password: "" },
    });
    viewer = rfb;
    rfb.scaleViewport = true;
    let failure = "";

    rfb.addEventListener("connect", () => {
        desktop.hidden = false;
        updateViewControls();
        keyboard.disabled = false;
        status.textContent = "Connected";
        rfb.focus({ preventScroll: true });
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
        setZoom(FIT);
        desktop.hidden = true;
        updateViewControls();
        keyboardField.hidden = true;
        keyboard.setAttribute("aria-expanded", "false");
        keyboardInput.value = "";
        status.textContent = failure || (event.detail.clean ? "Disconnected" : "Connection closed. Check the host.");
        username.focus();
    });
});

document.getElementById("disconnect").addEventListener("click", () => viewer?.disconnect());

zoomIn.addEventListener("click", () => setZoom(Math.min(MAX_ZOOM, zoom + ZOOM_STEP)));
zoomOut.addEventListener("click", () => setZoom(Math.max(FIT, zoom - ZOOM_STEP)));
zoomFit.addEventListener("click", () => setZoom(FIT));
pan.addEventListener("click", () => {
    if (panSurface.hidden) {
        setPan(true);
    } else {
        setPan(false);
        viewer?.focus({ preventScroll: true });
    }
});

panSurface.addEventListener("pointerdown", event => {
    if (drag || !event.isPrimary || event.button !== 0) return;
    panSurface.focus({ preventScroll: true });
    panSurface.setPointerCapture(event.pointerId);
    drag = {
        id: event.pointerId,
        x: event.clientX,
        y: event.clientY,
        left: desktopScroll.scrollLeft,
        top: desktopScroll.scrollTop,
    };
});
panSurface.addEventListener("pointermove", event => {
    if (drag?.id !== event.pointerId) return;
    desktopScroll.scrollTo(drag.left + drag.x - event.clientX, drag.top + drag.y - event.clientY);
});
panSurface.addEventListener("lostpointercapture", event => {
    if (drag?.id === event.pointerId) drag = null;
});

const panDirections = {
    ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1],
};
panSurface.addEventListener("keydown", event => {
    const direction = panDirections[event.key];
    if (!Array.isArray(direction)) return;
    event.preventDefault();
    desktopScroll.scrollBy(direction[0] * 48, direction[1] * 48);
});

document.addEventListener("keydown", event => {
    if (event.key === "Escape" && !panSurface.hidden) {
        event.preventDefault();
        setPan(false);
        viewer?.focus({ preventScroll: true });
    }
});

keyboard.addEventListener("click", () => {
    keyboardField.hidden = !keyboardField.hidden;
    keyboard.setAttribute("aria-expanded", String(!keyboardField.hidden));
    if (!keyboardField.hidden) keyboardInput.focus();
    else if (!panSurface.hidden) panSurface.focus({ preventScroll: true });
    else viewer?.focus({ preventScroll: true });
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
