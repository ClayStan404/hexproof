// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Hexproof contributors

import QtQuick

// Manual-table card inspection is opened by a primary click, never by a
// hover. The table is a deterministic local projection without a hub or
// gameplay commands; the window, pointer input and captures are native.
Item {
    id: driver
    property var steps: []
    property var assertions: []
    property var screenshots: []
    property int index: 0
    property bool acted: false
    property bool dispatching: false
    property bool finished: false
    property double stepStarted: Date.now()
    property real bearXBeforeDrag: 0
    property real bearXAfterDrag: 0

    function require(value, message) {
        if (!value) throw new Error(message)
    }
    function find(name) {
        return auditProbe.find(auditWindow, name, {})
    }
    function add(name, action, check, timeout) {
        steps.push({name: name, action: action, check: check || (() => true), timeout: timeout || 20000})
    }
    function capture(name) {
        require(auditProbe.capture(auditWindow, name), "Cannot capture " + name)
        screenshots.push(name + ".png")
    }
    // Read lazily: the audit window is attached after this driver is created.
    function table() {
        return auditWindow ? auditWindow.stack.currentItem : null
    }
    // The preview item is disabled for single-face cards, so the audit's
    // usable-item selector cannot find it; walk the item tree instead.
    function visual(name, parent) {
        if (!parent) return null
        if (parent.objectName === name) return parent
        for (const child of parent.children || []) {
            const match = visual(name, child)
            if (match) return match
        }
        return null
    }
    function previewOpen() {
        const screen = table()
        const preview = visual("cardHoverPreview", auditWindow ? auditWindow.contentItem : null)
        return !!screen && !!screen.presentation && screen.presentation.hoverPreviewVisible === true
               && !!preview && preview.visible === true
    }
    function inspectedName() {
        const screen = table()
        const card = screen && screen.presentation ? screen.presentation.inspectedCard : null
        return card && card.name ? card.name : ""
    }
    function ready(name) {
        const item = find(name)
        return !!item && item.width > 0 && item.height > 0 && auditProbe.canInteract(item)
    }
    function hoveredWithoutPreview(name) {
        const item = find(name)
        return !!item && item.containsMouse === true && !previewOpen()
    }
    // The interaction MouseArea sits inside the card's drag item, whose own
    // position is the battlefield placement.
    function delegateX(id) {
        const area = find("battlefieldDrag" + id)
        return area && area.parent && area.parent.parent ? area.parent.parent.x : -1
    }
    function card(id, name, x, y) {
        return {id: id, name: name, ownerSeat: 0, visible: true, position: {x: x, y: y}}
    }

    function prepareTable() {
        const hand = [{id: "hand-bolt", name: "Lightning Bolt", setCode: "M11", collectorNumber: "149"},
                      {id: "hand-island", name: "Island", setCode: "M11", collectorNumber: "235"}]
        require(auditProbe.applyManualTableFixture({
            roomId: "INSPECT", name: "Click inspection", format: "modern", deckFormat: "modern",
            rulesMode: "manual", hostingMode: "server", hostConnected: true, maxSeats: 2,
            phase: "started", matchMode: "bo3", role: "player", seatIndex: 0, host: true,
            seats: [{occupied: true, displayName: "Inspection preview", host: true, deckSelected: true, ready: true, loaded: true},
                    {occupied: true, displayName: "Opponent preview", host: false, deckSelected: true, ready: true, loaded: true}]
        }, {gameId: "inspection-game", log: [], stack: [], revealed: [], arrows: [], attachments: [], seats: [
            {seat: 0, displayName: "Inspection preview", life: 20, handCount: hand.length, libraryCount: 40,
             hand: hand,
             battlefield: [card("field-bear", "Grizzly Bears", 0.25, 0.5), card("field-ring", "Sol Ring", 0.6, 0.5)],
             graveyard: [{id: "grave-opt", name: "Opt", ownerSeat: 0}], exile: [], commandZone: [], counters: []},
            {seat: 1, displayName: "Opponent preview", life: 20, handCount: 0, libraryCount: 40,
             hand: [], battlefield: [], graveyard: [], exile: [], commandZone: [], counters: []}
        ]}), "Cannot apply the manual table fixture")
        auditWindow.showTable()
    }

    function plan() {
        add("Dismiss first-launch notices", () => {
            for (const name of ["dismissSponsorsButton", "laterCardArtRepairButton"]) {
                const item = find(name)
                if (item) { require(auditProbe.click(item), "Cannot dismiss " + name); return false }
            }
            return !!find("mainMenuSettingsButton")
        })
        add("Open the production manual table with the inspection fixture", () => prepareTable(),
            () => ready("battlefieldDragfield-bear") && ready("battlefieldDragfield-ring")
               && ready("handCardInteraction0") && ready("graveyardBrowserButton0")
               && ready("tableSettingsButton"))
        add("Hover a battlefield card", () => auditProbe.hover(find("battlefieldDragfield-bear")),
            () => hoveredWithoutPreview("battlefieldDragfield-bear"))
        add("Capture the hovered battlefield card", () => {
            require(!previewOpen(), "Hovering a battlefield card opened the preview")
            capture("hover-battlefield-no-preview")
        })
        add("Click the hovered battlefield card", () => auditProbe.click(find("battlefieldDragfield-bear")),
            () => previewOpen() && inspectedName() === "Grizzly Bears"
               && table().selectedBattlefieldCardId === "field-bear")
        add("Capture the click-opened battlefield preview", () => capture("click-battlefield-preview"))
        add("Click another battlefield card", () => {
            require(auditProbe.hover(find("battlefieldDragfield-ring")), "Cannot hover the second card")
            return auditProbe.click(find("battlefieldDragfield-ring"))
        }, () => previewOpen() && inspectedName() === "Sol Ring"
              && table().selectedBattlefieldCardId === "field-ring")
        add("Capture the switched battlefield preview", () => capture("click-second-card-switches"))
        add("Leave the clicked battlefield card", () => auditProbe.hover(find("tableSettingsButton")),
            () => find("battlefieldDragfield-ring").containsMouse === false && !previewOpen())
        add("Capture the table after leaving the card", () => capture("leave-battlefield-no-preview"))
        add("Hover a hand card", () => auditProbe.hover(find("handCardInteraction0")),
            () => hoveredWithoutPreview("handCardInteraction0"))
        add("Capture the hovered hand card", () => {
            require(!previewOpen(), "Hovering a hand card opened the preview")
            capture("hover-hand-no-preview")
        })
        add("Click the hand card", () => auditProbe.click(find("handCardInteraction0")),
            () => previewOpen() && inspectedName() === "Lightning Bolt")
        add("Capture the click-opened hand preview", () => capture("click-hand-preview"))
        add("Leave the clicked hand card", () => auditProbe.hover(find("tableSettingsButton")),
            () => find("handCardInteraction0").containsMouse === false && !previewOpen())
        add("Drag a battlefield card to another battlefield position", () => {
            bearXBeforeDrag = delegateX("field-bear")
            return auditProbe.drag(find("battlefieldDragfield-bear"), find("battlefieldZone0"))
        }, () => {
            // Without a hub the drop's move command cannot be sent. That
            // error proves the gesture was handled as a drag, not a click.
            if (!String(ws.lastError)) return false
            bearXAfterDrag = delegateX("field-bear")
            return !previewOpen()
        })
        add("Capture the table after the drag", () => {
            require(!previewOpen(), "Dragging a battlefield card opened the preview")
            capture("drag-battlefield-no-preview")
        })
        add("Click a battlefield card before completing a double-click", () => auditProbe.click(find("battlefieldDragfield-ring")),
            () => previewOpen() && inspectedName() === "Sol Ring")
        add("Complete the double-click that taps the card", () => auditProbe.doubleClick(find("battlefieldDragfield-ring")),
            () => !previewOpen())
        add("Capture the table after the tap gesture", () => {
            require(!previewOpen(), "A tap/untap double-click left a preview open")
            capture("double-click-tap-no-preview")
        })
        add("Hover the graveyard pile", () => auditProbe.hover(find("graveyardBrowserButton0")),
            () => hoveredWithoutPreview("graveyardBrowserButton0"))
        add("Capture the hovered graveyard pile", () => {
            require(!previewOpen(), "Hovering a zone pile opened the preview")
            capture("hover-graveyard-no-preview")
        })
        add("Click the graveyard pile to browse it", () => auditProbe.click(find("graveyardBrowserButton0")),
            () => table().publicZoneBrowser.opened === true)
        add("Capture the opened zone browser", () => {
            require(!previewOpen(), "A floating preview opened above the zone browser")
            require(visual("tableModalInputShield", auditWindow.contentItem).visible,
                    "The zone browser did not shield the table")
            capture("click-graveyard-opens-browser")
        })
    }
    function finish(error) {
        if (finished) return
        finished = true
        if (error && auditProbe.capture(auditWindow, "failure")) screenshots.push("failure.png")
        const geometry = auditProbe.observe(auditWindow)
        auditProbe.record("window-geometry", geometry)
        auditProbe.record("result", {
            status: error ? "failed" : "passed",
            scenario: "table-click-inspection",
            error: error || "",
            pendingStep: index < steps.length ? steps[index].name : "",
            assertions: assertions,
            requiredScreenshots: screenshots,
            evidence: auditProbe.environment("AUDIT_OS_INPUT_HELPER") ? "native-os-input" : "native-qt-input",
            roomAndSnapshotSetup: "fixture",
            bearXBeforeDrag: bearXBeforeDrag,
            bearXAfterDrag: bearXAfterDrag,
            dragError: String(ws.lastError),
            requestedWindowMode: geometry.requestedWindowMode,
            windowMode: geometry.windowMode,
            width: geometry.width,
            height: geometry.height,
            dpr: geometry.dpr,
            screenGeometry: geometry.screenGeometry,
            coverage: "Manual-table inspection opens on a primary click for battlefield and hand cards, never on hover or drag, closes when the pointer leaves, stays closed after a tap double-click, and zone piles browse on click without a floating preview"
        })
        auditProbe.finish(error ? 1 : 0)
    }
    Component.onCompleted: plan()
    Timer {
        interval: 60
        repeat: true
        running: !driver.finished
        onTriggered: {
            if (driver.dispatching) return
            driver.dispatching = true
            try {
                if (driver.index >= driver.steps.length) { driver.finish(""); return }
                if (auditWindow.stack.busy) return
                const step = driver.steps[driver.index]
                if (!driver.acted) {
                    if (step.action() === false) {
                        driver.require(Date.now() - driver.stepStarted < step.timeout, "Cannot reach: " + step.name)
                        return
                    }
                    driver.acted = true
                }
                if (step.check()) {
                    driver.assertions.push({step: step.name, elapsedMs: Date.now() - driver.stepStarted})
                    driver.index++
                    driver.acted = false
                    driver.stepStarted = Date.now()
                } else driver.require(Date.now() - driver.stepStarted < step.timeout, "Timed out: " + step.name)
            } catch (error) {
                driver.finish(String(error))
            } finally {
                driver.dispatching = false
            }
        }
    }
}
