import json
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from tools.tests.test_droiddeck_fex import AppInfoTest

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SESSION = BIN / "droiddeck-session"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
EAC = 1826330
SCOUT = 1070560
EAC_ID = str(EAC)
SCOUT_ID = str(SCOUT)
EAC_NAME = "Proton EasyAntiCheat Runtime"
SCOUT_NAME = "Steam Linux Runtime 1.0 (scout)"


def tool(name, osarch="", kind="tool", installdir=None):
    return {
        "common": {"name": name, "oslist": "linux", "osarch": osarch, "type": kind},
        "config": {"installdir": installdir or name},
    }


class SteamToolManifestSeedTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.steam = self.root / "Steam"
        (self.steam / "appcache").mkdir(parents=True)
        (self.steam / "steamapps").mkdir()
        self.entries = {EAC: tool(EAC_NAME), SCOUT: tool(SCOUT_NAME)}
        self.write_appinfo()

    def write_appinfo(self, entries=None):
        COMPAT["APPINFO_CACHE"].clear()
        (self.steam / "appcache/appinfo.vdf").write_bytes(
            AppInfoTest.appinfo(self.entries if entries is None else entries))

    def manifest(self, app, root=None):
        return (root or self.steam) / ("steamapps/appmanifest_%s.acf" % app)

    def seed(self):
        return COMPAT["seed_unavailable_arm64_tools"](str(self.steam))

    def test_seeds_bare_manifests_for_unavailable_tool_dependencies(self):
        self.assertEqual(self.seed(), [EAC_ID, SCOUT_ID])
        for app, name in ((EAC_ID, EAC_NAME), (SCOUT_ID, SCOUT_NAME)):
            text = self.manifest(app).read_text()
            for expected in ('"appid" "%s"' % app, '"Universe" "1"', '"StateFlags" "4"',
                             '"name" "%s"' % name, '"installdir" "%s"' % name,
                             '"AutoUpdateBehavior" "1"'):
                self.assertIn(expected, text)
        self.assertFalse(self.manifest("976730").exists())

    def test_seeding_is_idempotent(self):
        self.seed()
        first = {app: self.manifest(app).read_text() for app in (EAC_ID, SCOUT_ID)}
        self.assertEqual(self.seed(), [])
        self.assertEqual({app: self.manifest(app).read_text() for app in first}, first)

    def test_a_real_install_in_another_library_is_never_overwritten(self):
        other = self.root / "SD"
        (other / "steamapps").mkdir(parents=True)
        existing = '"AppState"\n{\n\t"appid"\t"%s"\n\t"StateFlags"\t"4"\n}\n' % SCOUT_ID
        (other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).write_text(existing)
        (self.steam / "steamapps/libraryfolders.vdf").write_text(
            '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}\n' % other)
        self.assertEqual(self.seed(), [EAC_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())
        self.assertEqual((other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).read_text(), existing)

    def test_a_partial_install_in_another_library_is_completed_in_place(self):
        other = self.root / "SD"
        (other / "steamapps").mkdir(parents=True)
        partial = '"AppState"\n{\n\t"appid"\t"%s"\n\t"StateFlags"\t"2"\n}\n' % SCOUT_ID
        (other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).write_text(partial)
        (self.steam / "steamapps/libraryfolders.vdf").write_text(
            '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}\n' % other)
        self.assertEqual(self.seed(), [EAC_ID, SCOUT_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())
        self.assertIn('"StateFlags" "4"',
                      (other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).read_text())

    def test_a_real_install_in_any_library_wins_over_a_partial_one(self):
        other = self.root / "SD"
        (other / "steamapps").mkdir(parents=True)
        partial = '"AppState"\n{\n\t"appid"\t"%s"\n\t"StateFlags"\t"2"\n}\n' % SCOUT_ID
        installed = '"AppState"\n{\n\t"appid"\t"%s"\n\t"StateFlags"\t"4"\n}\n' % SCOUT_ID
        self.manifest(SCOUT_ID).write_text(partial)
        (other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).write_text(installed)
        (self.steam / "steamapps/libraryfolders.vdf").write_text(
            '"libraryfolders"\n{\n\t"0"\n\t{\n\t\t"path"\t\t"%s"\n\t}\n}\n' % other)
        self.assertEqual(self.seed(), [EAC_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(), partial)
        self.assertEqual((other / ("steamapps/appmanifest_%s.acf" % SCOUT_ID)).read_text(), installed)

    def test_a_failed_write_leaves_no_manifest_behind(self):
        real_link = COMPAT["os"].link

        def fail_for_scout(source, target):
            if SCOUT_ID in str(target):
                raise OSError("disk full")
            return real_link(source, target)

        with mock.patch.object(COMPAT["os"], "link", side_effect=fail_for_scout):
            self.assertEqual(self.seed(), [EAC_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())
        self.assertEqual(sorted(p.name for p in (self.steam / "steamapps").iterdir()),
                         ["appmanifest_%s.acf" % EAC_ID])
        self.assertEqual(self.seed(), [SCOUT_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(),
                         COMPAT["manifest_text"](SCOUT_ID, SCOUT_NAME, SCOUT_NAME, True))

    def test_new_manifest_publication_preserves_a_concurrent_install(self):
        real_link = COMPAT["os"].link
        installed = COMPAT["manifest_text"](SCOUT_ID, "Existing tool", "Existing", False)

        def publish(source, target):
            if SCOUT_ID in str(target):
                Path(target).write_text(installed)
            return real_link(source, target)

        with mock.patch.object(COMPAT["os"], "link", side_effect=publish):
            self.assertEqual(self.seed(), [EAC_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(), installed)
        self.assertEqual(self.seed(), [])
        self.assertFalse(list((self.steam / "steamapps").glob(".appmanifest_*")))

    def test_partial_staged_write_is_not_published_and_retry_repairs(self):
        real_temporary = COMPAT["tempfile"].NamedTemporaryFile

        def temporary(*args, **kwargs):
            output = real_temporary(*args, **kwargs)
            real_write = output.write

            def write(text):
                if SCOUT_ID in text:
                    real_write(text[:text.index('    "installdir"')])
                    output.flush()
                    raise OSError("disk full")
                return real_write(text)

            output.write = write
            return output

        with mock.patch.object(COMPAT["tempfile"], "NamedTemporaryFile", side_effect=temporary):
            self.assertEqual(self.seed(), [EAC_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())
        self.assertFalse(list((self.steam / "steamapps").glob(".appmanifest_*")))
        self.assertEqual(self.seed(), [SCOUT_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(),
                         COMPAT["manifest_text"](SCOUT_ID, SCOUT_NAME, SCOUT_NAME, True))

    def test_failed_replacement_preserves_partial_manifest_and_retry_repairs(self):
        partial = '"AppState" { "appid" "%s" "StateFlags" "2" }' % SCOUT_ID
        self.manifest(SCOUT_ID).write_text(partial)
        with mock.patch.object(COMPAT["os"], "replace", side_effect=OSError("disk full")):
            self.assertEqual(self.seed(), [EAC_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(), partial)
        self.assertFalse(list((self.steam / "steamapps").glob(".appmanifest_*")))
        self.assertEqual(self.seed(), [SCOUT_ID])
        self.assertEqual(self.manifest(SCOUT_ID).read_text(),
                         COMPAT["manifest_text"](SCOUT_ID, SCOUT_NAME, SCOUT_NAME, True))

    def test_tools_with_an_arm64_depot_are_skipped(self):
        entries = dict(self.entries)
        entries[SCOUT] = tool(SCOUT_NAME, osarch="arm64")
        self.write_appinfo(entries)
        self.assertEqual(self.seed(), [EAC_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())

    def test_an_app_that_is_not_a_tool_is_skipped(self):
        entries = dict(self.entries)
        entries[SCOUT] = tool(SCOUT_NAME, kind="game")
        self.write_appinfo(entries)
        self.assertEqual(self.seed(), [EAC_ID])
        self.assertFalse(self.manifest(SCOUT_ID).exists())

    def test_missing_appinfo_uses_the_display_names(self):
        (self.steam / "appcache/appinfo.vdf").unlink()
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(self.seed(), [EAC_ID, SCOUT_ID])
        self.assertIn('"name" "%s"' % SCOUT_NAME, self.manifest(SCOUT_ID).read_text())

    def test_flag_seeds_without_running_full_compatibility_setup(self):
        with mock.patch.object(COMPAT["sys"], "argv",
                               ["steam-compatibility", str(self.steam), "--seed-arm64-tools"]):
            COMPAT["main"]()
        self.assertTrue(self.manifest(EAC_ID).is_file())
        self.assertTrue(self.manifest(SCOUT_ID).is_file())
        self.assertFalse((self.steam / "compatibilitytools.d").exists())

    def test_session_seeds_only_on_the_arm64_client_path(self):
        arm64, x64 = SESSION.read_text().split(
            "    else\n    _dd_x64_tool=$(droiddeck-steam-x64 --default-tool)", 1)
        self.assertIn('steam-compatibility "$steam_root" --seed-arm64-tools', arm64)
        self.assertNotIn("--seed-arm64-tools", x64)


class RuntimeDownloadBlockerTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.home = self.root / "home"
        self.steam = self.root / "Steam"
        self.state = self.root / "compat-state"
        (self.home / ".config/droiddeck").mkdir(parents=True)
        (self.steam / "appcache").mkdir(parents=True)
        (self.steam / "steamapps").mkdir()
        (self.steam / "config").mkdir()
        self.state.mkdir()

    def install_own_proton(self):
        own = self.steam / "compatibilitytools.d/DroidDeck-Proton 11-14.1"
        own.mkdir(parents=True, exist_ok=True)
        (own / "droiddeck-proton-wrap").write_text("")
        (own / "compatibilitytool.vdf").write_text(
            '"compatibilitytools" { "compat_tools" { "DroidDeck-Proton-11-14.1" { "install_path" "." } } }')

    def write_config(self, mapping):
        body = " ".join('"%s" { "name" "%s" "config" "" "priority" "250" }' % (app, tool)
                        for app, tool in mapping.items())
        (self.steam / "config/config.vdf").write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }' % body)

    def manifest(self, app):
        return self.steam / ("steamapps/appmanifest_%s.acf" % app)

    def test_fex_tools_on_demand_skips_fex_and_slr_until_needed(self):
        self.install_own_proton()
        self.write_config({"0": "DroidDeck-Proton-11-14.1", "100": "DroidDeck-Proton-11-14.1"})
        env = {"HOME": str(self.home), "DD_VALVE_PROTON": "0", "DD_FEX_ON_DEMAND": "1"}
        with mock.patch.dict("os.environ", env, clear=False):
            self.assertEqual(COMPAT["tool_downloads"](str(self.steam)), [])
            self.assertFalse(COMPAT["fex_tools_needed"](str(self.steam)))
            # Switching a game to droiddeck-fex makes FEX dependencies needed.
            self.write_config({"0": "DroidDeck-Proton-11-14.1", "200": "droiddeck-fex"})
            self.assertTrue(COMPAT["fex_tools_needed"](str(self.steam)))
            self.assertEqual(
                COMPAT["tool_downloads"](str(self.steam)),
                [("3127680", "install"), ("1628350", "install"), ("4183110", "install")],
            )
            # Removing the FEX mapping and touching fex-wanted also makes FEX needed.
            self.write_config({"0": "DroidDeck-Proton-11-14.1"})
            (self.home / ".config/droiddeck/fex-wanted").write_text("1\n")
            self.assertTrue(COMPAT["fex_tools_needed"](str(self.steam)))

    def test_blocker_requires_own_proton_before_seeding(self):
        env = {"HOME": str(self.home), "DD_BLOCK_STEAM_RUNTIMES": "1"}
        with mock.patch.dict("os.environ", env, clear=False):
            seeded, removed = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
        self.assertEqual(seeded, [])
        self.assertEqual(removed, [])
        self.assertFalse(self.manifest("4628740").exists())

    def test_steam_recommended_config_does_not_release_runtime_block(self):
        self.install_own_proton()
        self.write_config({
            "0": "DroidDeck-Proton-11-14.1",
            "100": "proton_experimental",
            "200": "steamlinuxruntime_sniper",
        })
        env = {
            "HOME": str(self.home), "DD_VALVE_PROTON": "0", "DD_FEX_ON_DEMAND": "1",
            "DD_BLOCK_STEAM_RUNTIMES": "1",
        }
        with mock.patch.dict("os.environ", env, clear=False):
            self.assertFalse(COMPAT["valve_proton_needed"](str(self.steam)))
            self.assertFalse(COMPAT["fex_tools_needed"](str(self.steam)))
            seeded, removed = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
            self.assertEqual(removed, [])
            for app in ("1493710", "1628350", "4183110", "4427310", "4628740"):
                self.assertIn(app, seeded)
                self.assertTrue(self.manifest(app).is_file())

    def test_explicit_valve_proton_request_releases_only_the_valve_group(self):
        self.install_own_proton()
        self.write_config({"0": "DroidDeck-Proton-11-14.1"})
        (self.state / "request.json").write_text(json.dumps({
            "seq": 1, "valve": True, "dir": "Proton 11.0 (ARM64)",
        }))
        env = {
            "HOME": str(self.home), "DD_VALVE_PROTON": "0", "DD_FEX_ON_DEMAND": "1",
            "DD_BLOCK_STEAM_RUNTIMES": "1",
        }
        with mock.patch.dict("os.environ", env, clear=False):
            seeded, removed = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
            self.assertEqual(removed, [])
            self.assertNotIn("4427310", seeded)
            self.assertIn("3127680", seeded)
            self.assertFalse(self.manifest("4427310").exists())
            self.assertTrue(self.manifest("3127680").is_file())

    def test_blocker_seeds_stubs_cleans_partials_preserves_real_and_restores_on_off(self):
        self.install_own_proton()
        self.write_config({"0": "DroidDeck-Proton-11-14.1"})
        entries = {
            4628740: {
                "common": {"name": "Proton 11.0 (ARM64)", "oslist": "linux", "osarch": "64", "type": "tool"},
                "config": {"installdir": "Proton 11.0 (ARM64)"},
                "depots": {"branches": {"public": {"buildid": "20481234"}}},
            },
        }
        COMPAT["APPINFO_CACHE"].clear()
        (self.steam / "appcache/appinfo.vdf").write_bytes(AppInfoTest.appinfo(entries))

        # Pre-populate a partial download for Proton 11 ARM64 (4628740)
        self.manifest("4628740").write_text('"AppState" { "appid" "4628740" "StateFlags" "1026" }')
        dl = self.steam / "steamapps/downloading/4628740"
        dl.mkdir(parents=True)
        (dl / "chunk.bin").write_text("partial")
        patch_file = self.steam / "steamapps/downloading/state_4628740_4628741.patch"
        patch_file.write_text("patch")
        tmp_dir = self.steam / "steamapps/temp/4628740"
        tmp_dir.mkdir(parents=True)
        (tmp_dir / "part").write_text("tmp")

        # Pre-populate a REAL completed install for SLR 3.0 sniper (1628350)
        real_manifest = '"AppState"\n{\n    "appid" "1628350"\n    "StateFlags" "4"\n    "SizeOnDisk" "123456"\n    "installdir" "SteamLinuxRuntime_sniper"\n}\n'
        self.manifest("1628350").write_text(real_manifest)
        sniper_dir = self.steam / "steamapps/common/SteamLinuxRuntime_sniper"
        sniper_dir.mkdir(parents=True)
        (sniper_dir / "run").write_text("#!/bin/sh\n")

        env = {"HOME": str(self.home), "DD_VALVE_PROTON": "0", "DD_FEX_ON_DEMAND": "1", "DD_BLOCK_STEAM_RUNTIMES": "1"}
        with mock.patch.dict("os.environ", env, clear=False):
            seeded, removed = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
            self.assertIn("4628740", seeded)
            self.assertIn("4185400", seeded)
            self.assertIn("1391110", seeded)
            self.assertNotIn("1628350", seeded)
            self.assertEqual(removed, [])

            # Partial artifacts for 4628740 were cleaned and replaced with a stub containing buildid
            self.assertFalse(dl.exists())
            self.assertFalse(patch_file.exists())
            self.assertFalse(tmp_dir.exists())
            p11_text = self.manifest("4628740").read_text()
            self.assertIn('"StateFlags" "4"', p11_text)
            self.assertIn('"AutoUpdateBehavior" "1"', p11_text)
            self.assertIn('"buildid" "20481234"', p11_text)
            self.assertIn('"DroidDeckRuntimeStub" "1"', p11_text)

            # Real install was untouched
            self.assertEqual(self.manifest("1628350").read_text(), real_manifest)
            # tool_downloads queues nothing while blocked
            self.assertEqual(COMPAT["tool_downloads"](str(self.steam)), [])
            # Idempotent second run
            seeded2, removed2 = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
            self.assertEqual((seeded2, removed2), ([], []))

            # Live unseed when a user switches a game to Linux x86 (FEX)
            _, live_removed = COMPAT["reconcile_runtime_stubs"](
                str(self.steam), names={"DroidDeck-Proton-11-14.1", "droiddeck-fex"},
                unseed_only=True, directory=str(self.state))
            self.assertIn("3127680", live_removed)
            self.assertIn("4183110", live_removed)
            self.assertFalse(self.manifest("3127680").exists())
            self.assertFalse(self.manifest("4183110").exists())
            # Real 1628350 and unrelated 4628740 remain intact
            self.assertEqual(self.manifest("1628350").read_text(), real_manifest)
            self.assertTrue(self.manifest("4628740").exists())

            # Simulate Steam rewriting 4628740 manifest and stripping custom DroidDeckRuntimeStub key
            self.manifest("4628740").write_text(
                '"AppState"\n{\n    "appid" "4628740"\n    "StateFlags" "4"\n    "SizeOnDisk" "0"\n    "installdir" "Proton 11.0 (ARM64)"\n}\n')

        # Turning blocker OFF removes tracked stubs (even stripped ones) while preserving real install
        with mock.patch.dict("os.environ", {"HOME": str(self.home), "DD_BLOCK_STEAM_RUNTIMES": "0"}, clear=False):
            seeded_off, removed_off = COMPAT["reconcile_runtime_stubs"](str(self.steam), directory=str(self.state))
        self.assertEqual(seeded_off, [])
        self.assertIn("4628740", removed_off)
        self.assertIn("4185400", removed_off)
        self.assertFalse(self.manifest("4628740").exists())
        self.assertFalse(self.manifest("4185400").exists())
        self.assertEqual(self.manifest("1628350").read_text(), real_manifest)


if __name__ == "__main__":
    unittest.main()
