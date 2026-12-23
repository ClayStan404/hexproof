// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Hexproof contributors

import QtQuick
import QtTest

// Manual-table inspection is opened by a primary click, never by a hover:
// cards on the visible-card surfaces preview on click, piles never float a
// preview, and drags or tap double-clicks leave the preview closed.
TestCase {
    id: testCase
    name: "TableInspection"
    when: windowShown

    readonly property alias testWindow: harness.testWindowObject
    readonly property alias tableHost: harness.tableHostObject
    readonly property alias mockWs: harness.mockWsObject
    readonly property alias mockRoomSession: harness.mockRoomSessionObject
    readonly property alias tableComponent: harness.tableComponentObject

    MatchLoadingTestHarness {
        id: harness
        testCase: testCase
    }

    function init() {
        verify(harness.reset())
    }

    function cleanup() {
        harness.cleanupHarness()
    }

    function ownCards() {
        return [{id: "inspect-forest", name: "Forest", ownerSeat: 0,
                 position: {x: 0.2, y: 0.5}},
                {id: "inspect-bear", name: "Grizzly Bears", ownerSeat: 0,
                 typeLine: "Creature — Bear", position: {x: 0.6, y: 0.5}}]
    }

    function ownHandCards() {
        return [{id: "inspect-bolt", name: "Lightning Bolt", setCode: "M11",
                 collectorNumber: "149"},
                {id: "inspect-island", name: "Island", setCode: "M11",
                 collectorNumber: "235"}]
    }

    function seatsCopy() {
        return JSON.parse(JSON.stringify(mockWs.gameSeats))
    }

    function installSurfaces(surfaces) {
        const seats = seatsCopy()
        let battlefield = false
        let hand = false
        for (let index = 0; index < surfaces.length; ++index) {
            const surface = surfaces[index]
            if (surface === "battlefield" || surface === "attachment")
                battlefield = true
            if (surface === "hand" || surface === "spectator-hand")
                hand = true
        }
        if (battlefield)
            seats[0].battlefield = ownCards()
        if (hand) {
            seats[0].hand = ownHandCards()
            seats[0].handCount = ownHandCards().length
        }
        mockWs.gameSeats = seats
        if (surfaces.indexOf("attachment") >= 0) {
            mockWs.gameAttachments = [{sourceCardId: "inspect-forest",
                                       targetCardId: "s1-c1"}]
        }
        if (surfaces.indexOf("shared") >= 0) {
            mockWs.gameStack = [{id: "inspect-stack-a", name: "Counterspell",
                                 ownerSeat: 0},
                                {id: "inspect-stack-b", name: "Opt",
                                 ownerSeat: 0}]
        }
        if (surfaces.indexOf("spectator-hand") >= 0) {
            mockWs.roomRole = "spectator"
            mockWs.seatIndex = -1
            mockRoomSession.spectatorsSeeHands = true
        }
    }

    function createTable() {
        const table = createTemporaryObject(tableComponent, tableHost, {
            width: testWindow.width, height: testWindow.height
        })
        verify(table !== null)
        verify(waitForRendering(table))
        return table
    }

    // The item under the pointer for one manual-table card surface. The
    // battlefield and hand results are the interaction MouseAreas.
    function cardTarget(table, surface, index) {
        switch (surface) {
        case "battlefield":
            return findChild(table, "battlefieldDrag" + ownCards()[index].id)
        case "hand":
            return findChild(table, "handCardInteraction" + index)
        case "shared":
            return findChild(table, "sharedCard" + index)
        case "attachment":
            return findChild(table, "attachmentOverlay" + ownCards()[0].id)
        case "spectator-hand":
            return findChild(table, "spectatorHandCard" + index)
        }
        return null
    }

    // A plain card map, never a model's role object: the id is what lets the
    // presentation controller reconcile the preview with later snapshots.
    function expectedCard(surface, index) {
        switch (surface) {
        case "battlefield":
            return ownCards()[index]
        case "hand":
        case "spectator-hand":
            return ownHandCards()[index]
        case "shared":
            return index === 0 ? {id: "inspect-stack-a", name: "Counterspell"}
                               : {id: "inspect-stack-b", name: "Opt"}
        case "attachment":
            return ownCards()[0]
        }
        return {}
    }

    // The preview is anchored to the item that owns the pointer handler.
    function expectedSource(surface, target) {
        return surface === "battlefield" || surface === "hand"
               ? target.parent : target
    }

    function readyTarget(table, surface, index) {
        let target = null
        tryVerify(() => {
            target = cardTarget(table, surface, index)
            return target !== null && target.width > 0 && target.height > 0
        }, 5000, surface + " target")
        verify(waitForRendering(target))
        return target
    }

    // Shared cards overlap vertically; their upper strip stays exposed.
    function pointerY(surface, target) {
        return surface === "shared" ? target.height * 0.15 : target.height / 2
    }

    function hoverTarget(table, surface, target) {
        mouseMove(table, 1, 1)
        mouseMove(target, target.width / 2, pointerY(surface, target))
    }

    function clickTarget(surface, target, modifiers) {
        mouseClick(target, target.width / 2, pointerY(surface, target),
                   Qt.LeftButton, modifiers || Qt.NoModifier)
    }

    function verifyPreviewClosed(table, message) {
        compare(table.presentation.hoverPreviewVisible, false, message)
        compare(findChild(table, "cardHoverPreview").visible, false, message)
    }

    function verifyHoverDoesNotInspect(table, message) {
        verifyPreviewClosed(table, message)
        compare(table.presentation.inspectedCard.name, undefined, message)
    }

    function cardSurfaces() {
        return [{tag: "battlefield-card", surface: "battlefield"},
                {tag: "hand-card", surface: "hand"},
                {tag: "shared-stack-card", surface: "shared"},
                {tag: "attachment-overlay", surface: "attachment"},
                {tag: "spectator-hand-card", surface: "spectator-hand"}]
    }

    function test_hoveringACardDoesNotOpenThePreview_data() {
        return cardSurfaces()
    }

    function test_hoveringACardDoesNotOpenThePreview(data) {
        installSurfaces([data.surface])
        const table = createTable()
        const target = readyTarget(table, data.surface, 0)
        hoverTarget(table, data.surface, target)
        wait(150)
        verifyHoverDoesNotInspect(table, "Hovering must not inspect " + data.tag)
    }

    function test_primaryClickOpensThePreviewForTheClickedCard_data() {
        return cardSurfaces()
    }

    function test_primaryClickOpensThePreviewForTheClickedCard(data) {
        installSurfaces([data.surface])
        const table = createTable()
        const target = readyTarget(table, data.surface, 0)
        hoverTarget(table, data.surface, target)
        verifyPreviewClosed(table, "Approaching " + data.tag
                            + " must not inspect it")
        clickTarget(data.surface, target)
        tryCompare(table.presentation, "hoverPreviewVisible", true,
                   1000, "Clicking must inspect " + data.tag)
        compare(table.presentation.inspectedCard.id,
                expectedCard(data.surface, 0).id)
        compare(table.presentation.inspectedCard.name,
                expectedCard(data.surface, 0).name)
        compare(table.presentation.inspectedSourceItem,
                expectedSource(data.surface, target))
        compare(findChild(table, "cardHoverPreview").visible, true)
        compare(mockWs.moveCount, 0, "Inspection never moves a card")
        compare(mockWs.setTappedCount, 0, "Inspection never taps a card")
    }

    function test_clickingAnotherCardSwitchesTheInspectedCard_data() {
        return cardSurfaces().filter(
                    entry => entry.surface !== "attachment")
    }

    function test_clickingAnotherCardSwitchesTheInspectedCard(data) {
        installSurfaces([data.surface])
        const table = createTable()
        const first = readyTarget(table, data.surface, 0)
        const second = readyTarget(table, data.surface, 1)
        hoverTarget(table, data.surface, first)
        clickTarget(data.surface, first)
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        compare(table.presentation.inspectedCard.id,
                expectedCard(data.surface, 0).id)
        hoverTarget(table, data.surface, second)
        clickTarget(data.surface, second)
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        compare(table.presentation.inspectedCard.id,
                expectedCard(data.surface, 1).id)
        compare(table.presentation.inspectedSourceItem,
                expectedSource(data.surface, second))
        mouseMove(table, 1, 1)
        tryCompare(table.presentation, "hoverPreviewVisible", false, 1000)
    }

    function test_spectatorHandPreviewClosesWhenTheCardBecomesUnavailable() {
        installSurfaces(["spectator-hand"])
        const table = createTable()
        const target = readyTarget(table, "spectator-hand", 0)
        hoverTarget(table, "spectator-hand", target)
        clickTarget("spectator-hand", target)
        tryCompare(table.presentation, "hoverPreviewVisible", true)

        const unrelated = seatsCopy()
        unrelated[1].life = 19
        mockWs.gameSeats = unrelated
        wait(100)
        verify(table.presentation.hoverPreviewVisible,
               "An unrelated table update must keep the preview open")

        const left = seatsCopy()
        left[0].hand = left[0].hand.slice(1)
        left[0].handCount = left[0].hand.length
        mockWs.gameSeats = left
        tryCompare(table.presentation, "hoverPreviewVisible", false, 1000,
                   "A card that leaves the visible hand must not stay inspected")
    }

    function test_battlefieldAndSharedClicksKeepTheirSelectionBehavior() {
        installSurfaces(["battlefield", "shared"])
        const table = createTable()
        const first = readyTarget(table, "battlefield", 0)
        const second = readyTarget(table, "battlefield", 1)
        clickTarget("battlefield", first)
        compare(table.selectedBattlefieldCardId, "inspect-forest")
        clickTarget("battlefield", second, Qt.ControlModifier)
        compare(table.selection.selectedCount(), 2,
                "Ctrl-click must still extend the selection")
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        compare(table.presentation.inspectedCard.id, "inspect-bear")

        const stack = readyTarget(table, "shared", 1)
        clickTarget("shared", stack)
        compare(table.selectedSharedCard.id, "inspect-stack-b",
                "Clicking a shared card must still select it")
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        compare(table.presentation.inspectedCard.id, "inspect-stack-b")
        compare(mockWs.moveCount, 0)
    }

    function test_leavingTheClickedCardClosesThePreview() {
        installSurfaces(["battlefield"])
        const table = createTable()
        const target = readyTarget(table, "battlefield", 0)
        // A real pointer is already over the card when it clicks.
        hoverTarget(table, "battlefield", target)
        clickTarget("battlefield", target)
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        mouseMove(table, 1, 1)
        tryCompare(table.presentation, "hoverPreviewVisible", false, 1000)
        compare(table.presentation.inspectedSourceItem, null)
        compare(table.selectedBattlefieldCardId, "inspect-forest",
                "Closing the preview must not clear the click selection")
    }

    function test_draggingABattlefieldCardDoesNotOpenThePreview() {
        installSurfaces(["battlefield"])
        const table = createTable()
        const area = readyTarget(table, "battlefield", 0)
        const card = area.parent
        const press = card.mapToItem(table, card.width / 2, card.height / 2)
        mouseMove(table, press.x, press.y)
        mousePress(table, press.x, press.y, Qt.LeftButton)
        // The dragged card follows the pointer, so leaving never closes a
        // preview here; only the missing click may keep one closed.
        for (let step = 1; step <= 10; ++step) {
            mouseMove(table, press.x + 9 * step, press.y + 5 * step, 0,
                      Qt.LeftButton)
            wait(20)
        }
        mouseRelease(table, press.x + 90, press.y + 50, Qt.LeftButton)
        tryCompare(mockWs, "moveCount", 1, 5000,
                   "The gesture must register as a drag")
        compare(mockWs.lastMove.cardId, "inspect-forest")
        wait(150)
        verifyPreviewClosed(table, "Dragging a card must not inspect it")
    }

    function test_draggingAHandCardDoesNotOpenThePreview() {
        installSurfaces(["hand"])
        const table = createTable()
        const area = readyTarget(table, "hand", 0)
        const card = area.parent
        const other = readyTarget(table, "hand", 1)
        const press = card.mapToItem(table, card.width / 2, card.height / 2)
        const drop = other.mapToItem(table, other.width * 0.8, other.height / 2)
        mouseMove(table, press.x, press.y)
        mousePress(table, press.x, press.y, Qt.LeftButton)
        for (let step = 1; step <= 10; ++step) {
            mouseMove(table, press.x + (drop.x - press.x) * step / 10,
                      press.y, 0, Qt.LeftButton)
            wait(20)
        }
        mouseRelease(table, drop.x, press.y, Qt.LeftButton)
        tryVerify(() => table.ownHand[0].id === "inspect-island", 5000,
                  "The gesture must register as a hand reorder")
        wait(150)
        verifyPreviewClosed(table, "Reordering a hand card must not inspect it")
    }

    function test_doubleClickStillTapsWithoutLeavingAPreview() {
        installSurfaces(["battlefield"])
        const table = createTable()
        const area = readyTarget(table, "battlefield", 0)
        const card = area.parent
        mouseDoubleClickSequence(card, card.width / 2, card.height / 2,
                                 Qt.LeftButton)
        compare(mockWs.setTappedCount, 1)
        compare(mockWs.lastTapped.cardId, "inspect-forest")
        wait(150)
        verifyPreviewClosed(table, "A tap gesture must not leave a preview open")
    }

    function test_clickingAFaceDownCardShowsOnlyTheCardBack() {
        const seats = seatsCopy()
        seats[0].battlefield = [{id: "inspect-hidden", name: "Willbender",
                                 faceDown: true, ownerSeat: 0,
                                 position: {x: 0.3, y: 0.5}}]
        mockWs.gameSeats = seats
        const table = createTable()
        const area = findChild(table, "battlefieldDraginspect-hidden")
        verify(area !== null)
        verify(waitForRendering(area))
        clickTarget("battlefield", area)
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        compare(table.presentation.inspectedCard.faceDown, true)
        compare(table.presentation.facePreview.faces.length, 0)
        compare(table.presentation.facePreview.imageSource, "")
        compare(findChild(table, "cardHoverPreviewHiddenArt").visible, true)
        compare(mockWs.setFaceDownCount, 0)
    }

    function test_openingAModalClosesAClickOpenedPreview() {
        installSurfaces(["battlefield"])
        const table = createTable()
        const area = readyTarget(table, "battlefield", 0)
        clickTarget("battlefield", area)
        tryCompare(table.presentation, "hoverPreviewVisible", true)
        table.publicZoneBrowser.showZone("Alice", 0, "graveyard")
        tryCompare(table.publicZoneBrowser, "opened", true)
        tryCompare(table.presentation, "hoverPreviewVisible", false)
        compare(findChild(table, "cardHoverPreview").visible, false)
    }

    function pileTargets() {
        return [{tag: "own-graveyard", objectName: "graveyardBrowserButton0",
                 zone: "graveyard"},
                {tag: "own-exile", objectName: "exileBrowserButton0",
                 zone: "exile"},
                {tag: "own-command", objectName: "commandZoneButton0",
                 zone: "command", commander: true},
                {tag: "opponent-graveyard", objectName: "graveyardBrowserButton1",
                 zone: "graveyard", opponent: true},
                {tag: "opponent-exile", objectName: "exileBrowserButton1",
                 zone: "exile", opponent: true},
                {tag: "opponent-command", objectName: "commandZoneButton1",
                 zone: "command", opponent: true, commander: true},
                {tag: "own-library", objectName: "ownLibraryZone",
                 revealedTop: 0},
                {tag: "opponent-library", objectName: "searchLibraryButton1",
                 revealedTop: 1, opponent: true}]
    }

    function test_pilesDoNotPreviewOnHoverAndKeepTheirClickBehavior_data() {
        return pileTargets()
    }

    function test_pilesDoNotPreviewOnHoverAndKeepTheirClickBehavior(data) {
        if (data.commander) {
            mockWs.format = "edh"
            const commandSeats = seatsCopy()
            const seat = data.opponent ? 1 : 0
            commandSeats[seat].commandZone = [
                        {id: "inspect-commander", name: "Tymna the Weaver",
                         commander: true, ownerSeat: seat}]
            commandSeats[seat].commanderTaxes = {"inspect-commander": 0}
            mockWs.gameSeats = commandSeats
        }
        if (data.revealedTop !== undefined) {
            const seats = seatsCopy()
            seats[data.revealedTop].libraryTopRevealed = true
            seats[data.revealedTop].libraryTopCard = {
                id: "inspect-top", name: "Forest", setCode: "M21",
                collectorNumber: "274"}
            mockWs.gameSeats = seats
        }
        const table = createTable()
        if (data.opponent) {
            findChild(table, "opponentZoneToggle1").clicked()
            tryVerify(() => findChild(table, "opponentZoneDock1") !== null)
        }
        let pile = null
        tryVerify(() => {
            pile = findChild(table, data.objectName)
            return pile !== null && pile.width > 0 && pile.height > 0
        }, 5000, data.tag)
        verify(waitForRendering(pile))
        mouseMove(table, 1, 1)
        mouseMove(pile, pile.width / 2, pile.height / 2)
        wait(150)
        verifyHoverDoesNotInspect(table, "Hovering must not inspect " + data.tag)

        mouseClick(pile, pile.width / 2, pile.height / 2, Qt.LeftButton)
        wait(150)
        verifyPreviewClosed(table, "Clicking must not float a preview over "
                            + data.tag)
        if (data.zone) {
            tryCompare(table.publicZoneBrowser, "opened", true)
            compare(table.publicZoneBrowser.zoneKey, data.zone)
            compare(findChild(table, "tableModalInputShield").visible, true)
            table.publicZoneBrowser.close()
            tryVerify(() => !table.publicZoneBrowser.opened)
        } else {
            compare(table.publicZoneBrowser.opened, false)
            compare(mockWs.drawCount, 0, "An inspection click must not draw")
        }
        compare(mockWs.moveCount, 0)
    }
}
