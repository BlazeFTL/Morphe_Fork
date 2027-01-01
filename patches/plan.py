import pathlib
import re

from core import (
    DEFAULT_UPSTREAM_APP_ID, FORK_APP_ID, FORK_REPO, P, balanced, find_outside_app, imp, mask, package_of,
)
from strings import (
    APK_BUTTON_STRINGS, FAVORITE_STRINGS, ICON, ICONS_MATERIAL, ICONS_SYMBOLS, OUR_STRINGS,
    PATCH_INTERVAL_STRINGS, PIN_STRINGS, SIGNING_STRINGS, icon_imports, strings_edit,
)
from identity import (
    GMS_RX, app_id_edit, app_name_edit, gservices_edit, no_gms_edit, prerelease_filter_edit,
    update_source_edit,
)
from prefs import PREFS_EDITS, vm_edit
from updates import (
    PARALLEL_LOAD, PATCH_UPDATE_INTERVAL_SETTING, PATCH_UPDATE_THROTTLE, app_gate, bundle_metadata_parallel,
    interval_default_edit, updates_row,
)
from signing import (
    SIGNATURE_RESTORER, adv_state, adv_switch, patching_state, patching_switch, worker_autoinstall,
    worker_sign,
)
from home import (
    FLOATING_APK_BUTTON, hbar_layout, hbar_param, header_flags, home_extract, home_flags, home_trailing,
    host_quiet_universal, nav_param, nav_pass, phead_param, phead_pass, pill_invoke, pill_param,
)
from favorites import (
    COMPONENT_EDITS, FAVORITE_PATCHES, card_longclick, card_params, card_star, make_dialog_edit,
)
from source_pins import PINNED_SOURCES, sources_pin, sources_pin_card, sources_pin_page
from source_panel import (
    FULLSCREEN_PANEL, LIST_OPTIONS_MENU, add_panel_full, sources_add_landscape, sources_search_first,
    sources_sort_dropdown,
)
from expert import EXPERT_SELECTION_BAR, bundles_app_first, expert_bar_all


def build_plan(ws):
    problems = []
    plan = []

    def locate(label, rx, hint, multi=False, exclude=()):
        hits = ws.find(rx, hint, exclude, multi)
        if not hits:
            problems.append("cannot locate %s (%s)" % (label, rx))
            return [] if multi else None
        if multi:
            return hits
        if len(hits) != 1:
            problems.append("ambiguous %s: %s" % (label, ", ".join(str(h.relative_to(ws.root)) for h in hits)))
            return None
        return hits[0]

    bundle_repo = locate("PatchBundleRepository", r"\bclass\s+PatchBundleRepository\b", P + "domain/repository/PatchBundleRepository.kt")
    prefs = locate("PreferencesManager", r"^class\s+PreferencesManager\b", P + "domain/manager/PreferencesManager.kt")
    vm = locate("SettingsViewModel", r"^class\s+SettingsViewModel\b", P + "ui/viewmodel/SettingsViewModel.kt")
    # Newest layout: the Patching section of the settings page, whose Expert mode switch the skip row follows
    adv = ws.find(r"\bfun\s+PatchingSection\s*\(", P + "ui/screen/settings/SettingsPage.kt")
    skip_edits = [
        ("skip signing state", patching_state),
        ("skip signing switch", patching_switch),
        ("icon imports", icon_imports),
    ]
    if len(adv) != 1:
        adv = ws.find(r"\bfun\s+AdvancedTabContent\s*\(", P + "ui/screen/settings/AdvancedTabContent.kt")
        skip_edits = [
            ("skip signing state", adv_state),
            ("skip signing switch", adv_switch),
            ("icon imports", icon_imports),
        ]
    if len(adv) != 1:
        # Older layouts split the tab into sections, the expert-only rows living with the GitHub token
        adv = ws.find(r"^[ \t]*GitHubPatSettingsItem\s*\(", P + "ui/screen/settings/advanced/UpdatesItems.kt")
    if len(adv) == 1:
        adv = adv[0]
    else:
        problems.append("cannot locate the expert settings rows (PatchingSection / AdvancedTabContent / GitHubPatSettingsItem call)")
        adv = None
    updates = locate("UpdatesItems", r"\bfun\s+UpdatesItems\s*\(", P + "ui/screen/settings/advanced/UpdatesItems.kt")
    worker = locate("PatcherWorker", r"^class\s+PatcherWorker\b", P + "patcher/worker/PatcherWorker.kt")
    card = locate("PatchCard", r"\bfun\s+PatchCard\s*\(", P + "ui/screen/home/ExpertPatchCard.kt")
    comps = locate("SurfaceCard", r"\bfun\s+SurfaceCard\s*\(", P + "ui/screen/shared/SettingComponents.kt")
    dialogs = locate("PatchCard call sites", r"(?<![\w.])PatchCard\s*\(", P + "ui/screen/home/ExpertModeDialog.kt",
                     multi=True, exclude=(card,) if card else ())
    choice = locate("PatchChoiceScreen", r"\bfun\s+PatchChoiceScreen\s*\(", P + "ui/screen/home/PatchChoiceScreen.kt")
    editor = locate("PatchSelectionEditor", r"\bclass\s+PatchSelectionEditor\b", P + "ui/viewmodel/PatchSelectionEditor.kt")
    bundleinfo = locate("PatchBundleInfo", r"\bclass\s+PatchBundleInfo\b", P + "patcher/patch/PatchBundleInfo.kt")
    lockstate = locate("PatchLockState", r"\b(?:class|interface)\s+PatchLockState\b", P + "patcher/patch/PatchLockState.kt")
    stripper = ws.find(r"\bobject\s+NativeLibs\b", P + "patcher/util/NativeLibs.kt")
    if not stripper:
        stripper = ws.find(r"\bobject\s+NativeLibStripper\b", P + "patcher/util/NativeLibStripper.kt")
    stripper_ext = None
    if not stripper:
        stripper_ext = find_outside_app(ws, r"\bobject\s+(?:NativeLibs|NativeLibStripper)\b")
        if stripper_ext:
            stripper = [stripper_ext[0]]
    pill = locate("FloatingPillBar", r"\bfun\s+FloatingPillBar\s*\(", P + "ui/screen/shared/FloatingPillBar.kt")
    nav = locate("MainPagerScaffold", r"\bfun\s+MainPagerScaffold\s*\(", P + "ui/screen/shared/MainNavigation.kt")
    home = locate("HomeScreen", r"\bfun\s+HomeScreen\s*\(", P + "ui/screen/HomeScreen.kt")
    app = locate("ManagerApplication", r"^class\s+ManagerApplication\b", P + "ManagerApplication.kt")
    hbar = locate("HeaderBar", r"\bfun\s+HeaderBar\s*\(", P + "ui/screen/shared/HeaderBar.kt")
    phead = locate("PageHeader", r"\bfun\s+PageHeader\s*\(", P + "ui/screen/shared/PageScaffold.kt")
    host_ext = None
    host = ws.find(r"\bclass\s+HostEvents\b")
    if len(host) == 1:
        host_ext = (host[0], None)
    else:
        found = find_outside_app(ws, r"\bclass\s+HostEvents\b")
        if found:
            host_ext = found
        else:
            problems.append("cannot locate HostEvents (patcher log STDIO printer)")
    selext = locate("PatchSelectionUtils", r"\bobject\s+PatchSelectionUtils\b", P + "util/PatchSelectionExtensions.kt")
    srcpage = locate("SourcesPageContent", r"\bfun\s+SourcesPageContent\s*\(", P + "ui/screen/sources/SourcesPage.kt")
    srccard = locate("BundleManagementCard", r"\bfun\s+BundleManagementCard\s*\(", P + "ui/screen/sources/SourceCard.kt")
    addpanel = locate("AddSourcePanel", r"\bfun\s+AddSourcePanel\s*\(", P + "ui/screen/sources/AddSourcePanel.kt")
    # The sources tour points at the add source button, which now floats beside the pill
    tour_state = ws.find(r"\bclass\s+OnboardingState\b", P + "ui/screen/home/OnboardingShowcase.kt")
    tour_enum = ws.find(r"\benum\s+class\s+TourTarget\b", P + "ui/screen/home/OnboardingShowcase.kt")
    tour_mod = ws.find(r"\bfun\s+Modifier\.tourTarget\s*\(", P + "ui/screen/home/OnboardingShowcase.kt")
    tour_pkgs = {package_of(ws.get(x[0])) for x in (tour_state, tour_enum, tour_mod) if len(x) == 1}
    if len(tour_state) != 1 or len(tour_enum) != 1 or len(tour_mod) != 1 or len(tour_pkgs) != 1:
        problems.append("cannot locate the tour (OnboardingState / TourTarget / Modifier.tourTarget)")
    elif not re.search(r"\bADD_SOURCE\b", mask(ws.get(tour_enum[0]))):
        problems.append("TourTarget.ADD_SOURCE not found")
    bundle_src = ws.find(r"\bsealed\s+class\s+PatchBundleSource\b", P + "domain/bundles/PatchBundleSource.kt")
    patchinfo = ws.find(r"\bclass\s+PatchInfo\b", P + "patcher/patch/PatchInfo.kt")
    toast = ws.find(r"\bfun\s+Context\.toast\s*\(", P + "util/Util.kt")
    # Newer upstream shows its messages through UserMessages instead of a toast helper
    usermsgs = ws.find(r"\bclass\s+UserMessages\b", P + "ui/screen/shared/UserMessages.kt")

    state = locate("Preference.getAsState", r"^fun\s+<\w+>\s+Preference<\w+>\.getAsState\b",
                   P + "ui/screen/shared/PreferenceState.kt")

    consts = api = None
    gms_files = []
    if FORK_REPO:
        consts = locate("Constants", r"\bconst\s+val\s+MANAGER_RELEASE_JSON_URL\b", P + "util/Constants.kt")
        api = locate("ReleaseAPI.checkAppUpdate", r"\bsuspend\s+fun\s+(?:checkAppUpdate|getAppUpdate)\s*\(", P + "network/api/ReleaseAPI.kt")
        gms_files = ws.find(GMS_RX.pattern, None, (), True)
        if not gms_files:
            problems.append("cannot locate the Google Play services check (isGooglePlayServicesAvailable)")

    strings = ws.main / "res" / "values" / "strings.xml"
    gradle = ws.root / "app" / "build.gradle.kts"
    gservices = ws.root / "app" / "google-services.json"
    for p in (strings, gradle, gservices):
        if not p.is_file():
            problems.append("missing " + str(p.relative_to(ws.root)))
    if problems:
        return None, problems
    ws.load(strings)
    ws.load(gradle)
    ws.load(gservices)

    ns = re.search(r'\bnamespace\s*=\s*"([^"]+)"', ws.get(gradle))
    idm = re.search(r'\bapplicationId\s*=\s*"([^"]+)"', ws.get(gradle))
    upstream = idm.group(1) if idm and idm.group(1) != FORK_APP_ID else DEFAULT_UPSTREAM_APP_ID
    if not ns:
        return None, ["namespace not found in app/build.gradle.kts"]
    if not (stripper and patchinfo and bundle_src and (usermsgs or toast)):
        missing = [n for n, v in (("NativeLibs", stripper), ("PatchInfo", patchinfo), ("PatchBundleSource", bundle_src),
                                  ("UserMessages / Context.toast", usermsgs or toast)) if not v]
        return None, ["cannot locate " + ", ".join(missing)]

    symbols = ws.find(r"^import\s+com\.composables\.icons\.materialsymbols\.MaterialSymbols\s*$",
                      P + "ui/screen/home/HomeAppsToolbar.kt")
    if not symbols:
        return None, ["cannot locate the MaterialSymbols import (HomeAppsToolbar.kt)"]
    ICON.clear()
    ICON.update(ICONS_SYMBOLS if symbols else ICONS_MATERIAL)

    if stripper_ext:
        util_pkg = package_of(stripper_ext[1])
        util_dir = ws.main / "java" / pathlib.Path(*util_pkg.split("."))
    else:
        util_dir = stripper[0].parent
        util_pkg = package_of(ws.get(stripper[0]))
    helper_dir = card.parent
    helper_pkg = package_of(ws.get(card))
    fmt = {
        "PKG": None,
        "NS": ns.group(1),
        "PREFS_PKG": package_of(ws.get(prefs)),
        "PATCHINFO_PKG": package_of(ws.get(patchinfo[0])),
        "BUNDLE_PKG": package_of(ws.get(bundle_src[0])),
        "STATE_IMPORT": state and "import %s.getAsState" % package_of(ws.get(state)),
        "TOAST_IMPORT": "import %s.UserMessages" % package_of(ws.get(usermsgs[0])) if usermsgs
        else "import %s.toast" % package_of(ws.get(toast[0])),
        "TOAST_DECL": "val messages: UserMessages = koinInject()" if usermsgs else "val context = LocalContext.current",
        "TOAST_CALL": (
            "messages.show(\n"
            "                if (wasFavorite) R.string.expert_mode_favorite_removed else R.string.expert_mode_favorite_added,\n"
            "                patch.displayName\n"
            "            )") if usermsgs else (
            "context.toast(\n"
            "                context.getString(\n"
            "                    if (wasFavorite) R.string.expert_mode_favorite_removed else R.string.expert_mode_favorite_added,\n"
            "                    patch.displayName\n"
            "                )\n"
            "            )"),
        "SHARED_PKG": package_of(ws.get(pill)),
        "TOUR_PKG": package_of(ws.get(tour_state[0])),
    }
    fmt.update({
        "SELUTILS_PKG": package_of(ws.get(selext)),
        "EDITOR_PKG": package_of(ws.get(editor)),
        "BUNDLEINFO_PKG": package_of(ws.get(bundleinfo)),
        "LOCKSTATE_PKG": package_of(ws.get(lockstate)),
    })
    fmt.update({"ICON_" + k: v for k, v in ICON.items()})

    def render(tpl, pkg):
        out = tpl.replace("@@PKG@@", pkg)
        for k, v in fmt.items():
            if v:
                out = out.replace("@@%s@@" % k, v)
        return out

    plan.append(("res/values/strings.xml", strings, [
        ("favorite strings", strings_edit(FAVORITE_STRINGS, "expert_mode_universal_patches")),
        ("skip signing strings", strings_edit(SIGNING_STRINGS, "settings_advanced_strip_unused_libs_description")),
        ("app name", app_name_edit),
        ("select APK button string", strings_edit(APK_BUTTON_STRINGS, "home_other_apps_action")),
        ("patch update interval strings", strings_edit(PATCH_INTERVAL_STRINGS, "settings_advanced_update_interval")),
        ("pin strings", strings_edit(PIN_STRINGS, "sources_management_source_disabled")),
    ]))
    plan.append(("app/build.gradle.kts", gradle, [("applicationId", app_id_edit)]))
    plan.append(("app/google-services.json", gservices, [("package_name", gservices_edit(upstream))]))
    plan.append((str(prefs.relative_to(ws.root)), prefs,
                 PREFS_EDITS + ([("update interval default", interval_default_edit)] if FORK_REPO else [])))
    plan.append((str(vm.relative_to(ws.root)), vm,
                 [("setSkipApkSigning", vm_edit)]))
    plan.append((str(adv.relative_to(ws.root)), adv, skip_edits))
    plan.append((str(worker.relative_to(ws.root)), worker, [
        ("import SignatureRestorer", imp(util_pkg + ".SignatureRestorer")),
        ("signing branch", worker_sign),
        ("auto-install guard", worker_autoinstall),
    ]))
    plan.append((str(pill.relative_to(ws.root)), pill, [
        ("pill trailing param", pill_param),
        ("pill trailing slot", pill_invoke),
    ]))
    plan.append((str(nav.relative_to(ws.root)), nav, [
        ("scaffold trailingAction param", nav_param),
        ("pill trailing pass-through", nav_pass),
    ]))
    land = ws.find(r"\bfun\s+isLandscape\s*\(", P + "ui/screen/shared/WindowSize.kt")
    land_pkg = package_of(ws.get(land[0])) if land else package_of(ws.get(pill))
    # Older upstream gates the toolbar button in HomeScreen with a flag, newer keeps it in HomeHeader
    legacy_flag = re.search(r"\bshowOtherAppsButton\s*=\s*(?:showOtherAppsButton|isLandscape\(\))", mask(ws.get(home)))
    header = ws.find(r"\bfun\s+HomeHeader\s*\(", P + "ui/screen/home/HomeHeader.kt")
    if not legacy_flag and len(header) != 1:
        return None, ["cannot locate the toolbar button (showOtherAppsButton flag / HomeHeader)"]
    home_edits = [
        ("pickApkFromFile extract", home_extract),
        ("trailing APK button", home_trailing),
    ]
    if legacy_flag:
        home_edits += [
            ("toolbar button landscape only", home_flags),
            ("import isLandscape", imp(land_pkg + ".isLandscape")),
        ]
    home_edits.append(("import FloatingTrailingAction", imp(helper_pkg + ".FloatingTrailingAction")))
    plan.append((str(home.relative_to(ws.root)), home, home_edits))
    if not legacy_flag:
        plan.append((str(header[0].relative_to(ws.root)), header[0], [
            ("toolbar button landscape only", header_flags),
            ("import isLandscape", imp(land_pkg + ".isLandscape")),
        ]))
    plan.append((str(app.relative_to(ws.root)), app, [
        ("patch update throttle", app_gate),
        ("import PatchUpdateThrottle", imp(package_of(ws.get(prefs)) + ".PatchUpdateThrottle")),
    ]))
    if FORK_REPO:
        plan.append((str(consts.relative_to(ws.root)), consts, [("fork update source", update_source_edit)]))
        plan.append((str(api.relative_to(ws.root)), api, [("stable channel accepts dev versions", prerelease_filter_edit)]))
        for g in gms_files:
            plan.append((str(g.relative_to(ws.root)), g, [("update worker without GMS gate", no_gms_edit)]))
    plan.append((str(updates.relative_to(ws.root)), updates, [("patch update interval row", updates_row)]))
    plan.append((str(bundle_repo.relative_to(ws.root)), bundle_repo, [("bundle metadata read in parallel", bundle_metadata_parallel)]))
    plan.append((str(hbar.relative_to(ws.root)), hbar, [
        ("header searchFirst param", hbar_param),
        ("header search toggle ahead of actions", hbar_layout),
    ]))
    plan.append((str(phead.relative_to(ws.root)), phead, [
        ("page header searchFirst param", phead_param),
        ("page header searchFirst pass-through", phead_pass),
    ]))
    page_edits = [
        ("sources header search first", sources_search_first),
        ("sources header add button landscape only", sources_add_landscape),
        ("import isLandscape", imp(land_pkg + ".isLandscape")),
    ] + ([
        ("sources sort and filter as a dropdown", sources_sort_dropdown),
        ("import ListOptionsMenuButton", imp(package_of(ws.get(pill)) + ".ListOptionsMenuButtons")),
    ] if symbols else [])
    pin_imports = [
        ("import pinned source icons", imp("com.composables.icons.materialsymbols.roundedfilled.*")),
        ("import rounded icons", imp("com.composables.icons.materialsymbols.rounded.*")),
        ("import ActionPillColors", imp(package_of(ws.get(pill)) + ".ActionPillColors")),
    ]
    if symbols and srccard == srcpage:
        page_edits += [("sources pin button and pinned-first order", sources_pin)] + pin_imports
    elif symbols:
        page_edits += [("sources pinned-first order", sources_pin_page)]
    plan.append((str(srcpage.relative_to(ws.root)), srcpage, page_edits))
    if symbols and srccard != srcpage:
        plan.append((str(srccard.relative_to(ws.root)), srccard,
                     [("sources pin button and pin mark", sources_pin_card)] + pin_imports))
    plan.append((str(addpanel.relative_to(ws.root)), addpanel, [("add source panel full screen", add_panel_full)]))
    host_path = host_ext[0]
    ws.ensure(host_path)
    plan.append((str(host_path.relative_to(ws.root)), host_path, [("quiet universal default notice", host_quiet_universal)]))
    plan.append((str(selext.relative_to(ws.root)), selext, [("expert bundles with app patches first", bundles_app_first)]))
    plan.append((str(comps.relative_to(ws.root)), comps, COMPONENT_EDITS))
    plan.append((str(card.relative_to(ws.root)), card, [
        ("PatchCard params", card_params),
        ("PatchCard long-press", card_longclick),
        ("PatchCard star", card_star),
    ]))
    for d in dialogs:
        plan.append((str(d.relative_to(ws.root)), d, [("favorites wiring", make_dialog_edit(helper_pkg))]))
    if symbols:
        plan.append((str(choice.relative_to(ws.root)), choice, [
            ("expert selection bar under the source tabs", expert_bar_all),
        ]))

    new_files = [
        (util_dir / "SignatureRestorer.kt", render(SIGNATURE_RESTORER, util_pkg)),
        (helper_dir / "FavoritePatches.kt", render(FAVORITE_PATCHES, helper_pkg)),
        (helper_dir / "FloatingApkButton.kt", render(FLOATING_APK_BUTTON, helper_pkg)),
        (pill.parent / "FullScreenPanel.kt", render(FULLSCREEN_PANEL, package_of(ws.get(pill)))),
        (prefs.parent / "PatchUpdateThrottle.kt", render(PATCH_UPDATE_THROTTLE, package_of(ws.get(prefs)))),
        (updates.parent / "PatchUpdateIntervalSetting.kt", render(PATCH_UPDATE_INTERVAL_SETTING, package_of(ws.get(updates)))),
        (bundle_repo.parent / "ParallelLoad.kt", render(PARALLEL_LOAD, package_of(ws.get(bundle_repo)))),
    ] + ([(srcpage.parent / "PinnedSources.kt", render(PINNED_SOURCES, package_of(ws.get(srcpage))))] if symbols else [])
    if symbols:
        new_files += [
            (helper_dir / "ExpertSelectionBar.kt", render(EXPERT_SELECTION_BAR, helper_pkg)),
            (pill.parent / "ListOptionsMenu.kt", render(LIST_OPTIONS_MENU, package_of(ws.get(pill)))),
        ]
    needles = [
        (r"\bval\s+skipApkSigning\s*=", prefs, "skipApkSigning preference"),
        (r"\bval\s+favoriteUniversalPatches\s*=", prefs, "favoriteUniversalPatches preference"),
        (r"\bfun\s+setSkipApkSigning\b", vm, "setSkipApkSigning"),
        (r"\bval\s+patchUpdateIntervalHours\s*=", prefs, "patchUpdateIntervalHours preference"),
        (r"\bval\s+lastPatchUpdateCheck\s*=", prefs, "lastPatchUpdateCheck preference"),
        (r"\bval\s+pinnedSourceKeys\s*=", prefs, "pinnedSourceKeys preference"),
    ]
    return (plan, new_files, adv, needles), []


def verify(ws, changed, strings_path, needles):
    errors = []
    for p in changed:
        if p.suffix == ".kt" and not balanced(mask(ws.get(p))):
            errors.append("%s: unbalanced brackets after edit" % p.relative_to(ws.root))
    strings_text = ws.get(strings_path)
    for p in changed:
        if p.suffix != ".kt":
            continue
        for name in set(re.findall(r"R\.string\.(\w+)", mask(ws.get(p)))):
            if name in OUR_STRINGS and 'name="%s"' % name not in strings_text:
                errors.append("%s: R.string.%s not defined" % (p.relative_to(ws.root), name))
    for rx, path, what in needles:
        if not re.search(rx, mask(ws.get(path))):
            errors.append("missing " + what)
    return errors
