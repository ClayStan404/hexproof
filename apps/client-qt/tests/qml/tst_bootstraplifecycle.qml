// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Hexproof contributors

import QtQuick
import QtTest

// Runs the maintained bootstrap scenario against a simulated application.
// The simulation provides only what the scenario observes: the controls each
// page shows, the production Settings navigation (a category pushes its module
// above the category list, and Back pops one page) and the catalog state
// changed by its own buttons. It is scenario logic coverage, not native GUI
// coverage; tools/ui-automation/run-native.py remains the product check.
TestCase {
    id: testCase
    name: "BootstrapLifecycle"
    when: windowShown

    readonly property string manifestPath: "card-shape-fixtures/manifest.json"
    readonly property string deckText: "4 Plains (TST) 1\n"

    // Page names from the bottom of the navigation stack; only the last is visible.
    QtObject {
        id: app

        property var pages: []
        // Every accepted click as {target, to}, with the page shown afterwards.
        property var clicks: []
        property bool downloadConfirmationOpen: false
        property bool stopped: false
        property var driver: null
        readonly property var pageControls: ({
            "main-menu": ["mainMenuSettingsButton", "mainMenuDeckLibraryButton", "mainMenuBody"],
            "settings-categories": ["screenBackButton", "settingsBody", "settingsLanguageModule",
                                    "settingsCatalogModule", "settingsManageArtButton"],
            "language": ["screenBackButton", "settingsBody", "settingsLanguageSelector",
                         "settingsCardLanguageSelector", "settingsCardArtProviderSelector"],
            "card-art": ["screenBackButton", "refreshArtInventoryButton"],
            "card-database": ["screenBackButton", "settingsBody", "settingsDownloadCatalogButton",
                              "settingsCheckCatalogUpdatesButton"],
            "library": ["deckLibraryImportButton"]
        })

        function currentPage() {
            return pages[pages.length - 1] || ""
        }

        // Like NativeAudit::find, a control is usable only while its page is visible.
        function find(name) {
            const controls = pageControls[currentPage()] || []
            if (controls.indexOf(name) >= 0
                    || (name === "confirmButton" && downloadConfirmationOpen))
                return {objectName: name}
            return null
        }

        function click(name) {
            switch (name) {
            case "screenBackButton":
                if (pages.length > 1)
                    pages.pop()
                break
            case "mainMenuSettingsButton":
                pages.push("settings-categories")
                break
            case "mainMenuDeckLibraryButton":
                pages.push("library")
                // The scenario has reached the last step under test. Stop its
                // step machine before it continues into the deck import.
                Qt.callLater(app.stopDriver)
                break
            case "settingsLanguageModule":
                pages.push("language")
                break
            case "settingsManageArtButton":
                pages.push("card-art")
                break
            case "settingsCatalogModule":
                pages.push("card-database")
                break
            case "settingsDownloadCatalogButton":
                downloadConfirmationOpen = true
                break
            case "confirmButton":
                downloadConfirmationOpen = false
                catalog.busy = true
                installTimer.restart()
                break
            case "settingsCheckCatalogUpdatesButton":
                catalog.checkingCatalogVersion = true
                versionCheckTimer.restart()
                break
            case "settingsCardArtProviderSelector":
                prefs.cardArtProvider = "parallel"
                break
            case "refreshArtInventoryButton":
            case "settingsLanguageSelector":
            case "settingsCardLanguageSelector":
                break
            default:
                return false
            }
            clicks.push({target: name, to: currentPage()})
            return true
        }

        function stopDriver() {
            for (const resource of driver.resources)
                resource.stop()
            app.stopped = true
        }
    }

    QtObject {
        id: catalog

        property bool installed: false
        property bool busy: false
        property bool checkingCatalogVersion: false
        property bool latestCatalogKnown: false
        property bool latestCatalogCompatible: false
        property bool catalogUpdateAvailable: false
        property bool enhancedIndexInstalled: false
        property bool chineseIndexInstalled: false
        property bool tokenCatalogInstalled: false
        property int installedCatalogSchemaVersion: 0
        property int latestCatalogSchemaVersion: 0
        property string installedCatalogVersion: ""
        property string latestCatalogVersion: ""
        property string packageName: ""
        property string status: ""
        property string lastError: ""
        property string operationError: ""
        property string catalogVersionError: ""

        function reset() {
            installed = false
            busy = false
            checkingCatalogVersion = false
            latestCatalogKnown = false
            latestCatalogCompatible = false
            catalogUpdateAvailable = false
            enhancedIndexInstalled = false
            chineseIndexInstalled = false
            tokenCatalogInstalled = false
            installedCatalogSchemaVersion = 0
            latestCatalogSchemaVersion = 0
            installedCatalogVersion = ""
            latestCatalogVersion = ""
            packageName = ""
            status = ""
        }

        function install() {
            installed = true
            busy = false
            enhancedIndexInstalled = true
            chineseIndexInstalled = true
            tokenCatalogInstalled = true
            installedCatalogSchemaVersion = 10
            installedCatalogVersion = "2026-12-27T10:33:47Z"
            packageName = "default_cards"
            status = "Catalog ready"
        }

        function checkVersion() {
            checkingCatalogVersion = false
            latestCatalogKnown = true
            latestCatalogCompatible = true
            latestCatalogVersion = installedCatalogVersion
            latestCatalogSchemaVersion = 10
        }
    }

    QtObject {
        id: library

        property int count: 0
        property bool hasMissingArt: false
        property string currentDeckName: ""
        property string currentDeckFormat: ""
        property string currentStatus: ""
        property int currentMainCount: 0
        property int currentSideboardCount: 0
        property int currentMissingImageCount: 0
        property bool currentReady: false
        property var mainCards: []
        property var sideboardCards: []
    }

    QtObject {
        id: prefs

        property string uiLanguage: "en"
        property string cardLanguage: "en"
        property string cardArtProvider: "auto"
    }

    QtObject {
        id: art

        property bool busy: false
        property var inventory: ({imageCount: 0, missingEntryCount: 0, orphanCount: 0})
    }

    QtObject {
        id: clientWindow

        property var stack: ({busy: false, currentItem: null})
    }

    Timer {
        id: installTimer
        interval: 40
        onTriggered: catalog.install()
    }

    Timer {
        id: versionCheckTimer
        interval: 40
        onTriggered: catalog.checkVersion()
    }

    QtObject {
        id: probe

        property var variables: ({})
        property var records: ({})
        property int exitCode: -1

        function environment(name) {
            return variables[name] || ""
        }

        function find(scope, name) {
            return app.find(name)
        }

        function click(item) {
            return !!item && app.click(item.objectName)
        }

        function readText(path) {
            if (path === manifestPath)
                return JSON.stringify({decks: {modern: {name: "Simulated deck", deckFormat: "modern",
                    textFile: "decks/modern.txt",
                    mainboard: [{count: 4, name: "Plains", setCode: "TST", collectorNumber: "1"}],
                    sideboard: []}}})
            return testCase.deckText
        }

        function record(name, value) {
            records[name] = value
            return true
        }

        function fixture(name, value) {
            return record(name, value)
        }

        function capture() { return true }
        function observe(scope) { return {} }
        function activate() { return true }
        function wheel() { return true }
        function key() { return true }
        function text() { return true }
        function share(name, value) {}
        function finish(code) { exitCode = code }
    }

    // The scenario resolves the application and audit probe by unqualified
    // names. The host declares them, as the other QML tests do for screens.
    Component {
        id: scenarioHostComponent
        Item {
            id: host

            property var auditProbe: probe
            property var auditWindow: clientWindow
            property var cardCatalog: catalog
            property var deckLibrary: library
            property var preferences: prefs
            property var cardArtManager: art
            property var driver: null

            Component.onCompleted: driver = Qt.createComponent(
                "../../../../tools/ui-automation/scenarios/BootstrapLifecycle.qml").createObject(host)
        }
    }

    function start(data) {
        app.pages = ["main-menu"]
        app.clicks = []
        app.downloadConfirmationOpen = false
        app.stopped = false
        probe.exitCode = -1
        probe.records = ({})
        // The runner always supplies a deck manifest; a row adds its own variables.
        probe.variables = Object.assign({AUDIT_DECK_MANIFEST: testCase.manifestPath}, data.variables)
        prefs.cardArtProvider = "auto"
        catalog.reset()
        if (data.installed)
            catalog.install()
        library.count = data.decks
        const host = createTemporaryObject(scenarioHostComponent, testCase)
        verify(host !== null)
        const driver = host.driver
        verify(driver !== null)
        app.driver = driver
        // Every simulated answer is synchronous, so the step machine can tick
        // quickly. A failing step still reports the same timeout error.
        for (const resource of driver.resources) {
            if (resource.interval > 20)
                resource.interval = 20
        }
        for (const step of driver.steps)
            step.timeout = 1500
        return driver
    }

    function recordedError() {
        return (probe.records.result || {}).error || "without a result"
    }

    function test_leavesSettingsThroughItsCategoryList_data() {
        return [
            {tag: "default online installation", variables: {}, installed: false, decks: 0,
             mode: "online-install",
             backTargets: ["settings-categories", "settings-categories", "settings-categories",
                           "main-menu"],
             lastSteps: ["Validate the actual official version response", "Return to settings categories",
                         "Return from Settings", "Open the library"]},
            {tag: "restarted process", variables: {AUDIT_STAGE: "2"}, installed: true, decks: 1,
             mode: "online-install",
             backTargets: ["settings-categories", "settings-categories", "main-menu"],
             lastSteps: ["Validate the actual official version response", "Return to settings categories",
                         "Return from Settings", "Open the library"]},
            {tag: "art download", variables: {AUDIT_BOOTSTRAP_MODE: "art-download"},
             installed: true, decks: 0, mode: "art-download",
             backTargets: ["settings-categories", "settings-categories", "main-menu"],
             lastSteps: ["Verify installed catalog and offline indexes", "Return from Settings",
                         "Open the library"]}
        ]
    }

    function test_leavesSettingsThroughItsCategoryList(data) {
        const driver = start(data)
        tryVerify(() => app.stopped || probe.exitCode >= 0, 20000)
        compare(probe.exitCode, -1, "The scenario stopped itself: " + recordedError())
        compare(driver.mode, data.mode)
        const passed = driver.assertions.map(assertion => assertion.name)
        compare(passed.slice(-data.lastSteps.length), data.lastSteps)
        const backTargets = app.clicks.filter(click => click.target === "screenBackButton")
            .map(click => click.to)
        compare(backTargets, data.backTargets)
    }
}
