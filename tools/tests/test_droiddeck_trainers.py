import json
import os
import runpy
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
T = runpy.run_path(str(BIN / "droiddeck-trainers"))
G = T["main"].__globals__
GAME = "/root/Games/Game/Game.exe"


def processes(*found):
    """The given command lines as the processes of /proc, numbered from 100."""
    table = {str(100 + at): list(words) for at, words in enumerate(found)}
    return mock.patch.multiple("os", listdir=lambda path: list(table)), \
        mock.patch.dict(G, {"arguments": lambda pid: table[pid], "environment": lambda pid: {}, "POLL": 0.01, "GONE": 0.05})


class GameTest(unittest.TestCase):
    def pid(self, game, *found):
        listing, table = processes(*found)
        with listing, table:
            return game.pid()

    def test_what_only_carries_the_games_path_is_not_the_game(self):
        for words in (
            ["/usr/bin/env", "-i", "DD_TRAINER_GAME=" + GAME, "/usr/local/bin/droiddeck-session", "run"],
            ["/usr/bin/python3", "/root/proton/proton", "waitforexitandrun", GAME],
            ["/root/steam/reaper", "SteamLaunch", "AppId=1", "--", "/root/proton/proton", "waitforexitandrun", GAME],
            ["droiddeck-trainers", "/root/session/trainers.json", GAME],
            ["wineserver", "-p"],
            ["C:\\windows\\system32\\steam.exe", "Z:\\root\\Games\\Game\\Game.exe"],
            ["/root/proton/files/bin/wine64-preloader", "c:\\windows\\system32\\steam.exe", GAME],
            ["Z:\\root\\Games\\Game\\MyGame.exe"],
        ):
            self.assertIsNone(self.pid(T["Game"](GAME), words), words)

    def test_the_game_is_found_by_its_wine_process(self):
        for words in (["Z:\\root\\Games\\Game\\Game.exe", "-windowed"], ["Z:\\root\\Games\\Game\\GAME.EXE"],
                      ["/root/proton/files/bin/wine64-preloader", GAME]):
            self.assertEqual(self.pid(T["Game"](GAME), words), "100")

    def test_a_launcher_leaves_the_game_it_started(self):
        game = T["Game"](GAME, ["/root/Games/Game/Trainer.exe"])
        real = ["Z:\\root\\Games\\Game\\bin\\Real.exe"]
        self.assertIsNone(self.pid(game, real))
        self.assertEqual(self.pid(game, ["Z:\\root\\Games\\Game\\Game.exe"]), "100")
        self.assertEqual(self.pid(game, real), "100")
        self.assertIsNone(self.pid(game, ["Z:\\root\\Games\\Game\\Trainer.exe"]))

    def test_what_a_trainer_starts_is_not_the_game(self):
        game = T["Game"](GAME, ["/root/Games/Game/Trainer.exe"])
        self.pid(game, ["Z:\\root\\Games\\Game\\Game.exe"])
        listing, table = processes(["Z:\\root\\Games\\Game\\Helper.exe"])
        with listing, table:
            self.assertEqual(game.pid(), "100")
            with mock.patch.dict(G, {"environment": lambda pid: {G["MARK"]: "1"}}):
                self.assertIsNone(game.pid())

    def test_the_game_is_gone(self):
        game = T["Game"](GAME)
        listing, table = processes()
        with listing, table:
            self.assertFalse(game.lasts(0.2))

    def test_script_target_tracks_game_exe_across_steam_and_nosteam_paths(self):
        script = "/root/Games/Game/scripts/Launch.cmd"
        game = T["Game"](script, ["/root/Games/Game/Trainer.exe"], root="/root/Games/Game")
        for non_game in (
            ["C:\\windows\\system32\\cmd.exe", "/c", "Z:\\root\\Games\\Game\\scripts\\Launch.cmd"],
            ["/root/proton/files/bin/wine64-preloader", "C:\\windows\\system32\\cmd.exe", "/c", script],
            ["C:\\windows\\system32\\steam.exe", "Z:\\root\\Games\\Game\\scripts\\Launch.cmd"],
            ["Z:\\root\\Games\\Game\\Trainer.exe"],
            ["Z:\\root\\Other\\scripts\\Unrelated.exe"],
        ):
            self.assertIsNone(self.pid(game, non_game), non_game)

        self.assertEqual(self.pid(game, ["Z:\\root\\Games\\Game\\bin\\Real.exe"]), "100")
        self.assertEqual(self.pid(game, ["Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\rootfs\\root\\Games\\Game\\bin\\Real.exe"]), "100")
        self.assertEqual(self.pid(game, ["/root/proton/files/bin/wine64-preloader", "/root/Games/Game/bin/Real.exe"]), "100")

        listing, table = processes(["Z:\\root\\Games\\Game\\Helper.exe"])
        with listing, table:
            with mock.patch.dict(G, {"environment": lambda pid: {G["MARK"]: "1"}}):
                self.assertIsNone(game.pid())

        listing, table = processes()
        with listing, table:
            self.assertFalse(game.lasts(0.2))

    def test_directory_matching_uses_full_path_not_basename(self):
        script_a = "/root/Games/A/bin/Launch.cmd"
        game_a = T["Game"](script_a, ["/root/Games/A/Trainer.exe"])
        self.assertIsNone(self.pid(game_a, ["Z:\\root\\Games\\B\\bin\\Other.exe"]))
        self.assertIsNone(self.pid(game_a, ["Z:\\root\\Games\\A2\\bin\\Other.exe"]))
        self.assertEqual(self.pid(game_a, ["Z:\\root\\Games\\A\\bin\\Real.exe"]), "100")

        game_a_rooted = T["Game"]("/root/Games/A/scripts/Launch.cmd", ["/root/Games/A/Trainer.exe"], root="/root/Games/A")
        self.assertIsNone(self.pid(game_a_rooted, ["Z:\\root\\Games\\B\\bin\\Other.exe"]))
        self.assertEqual(self.pid(game_a_rooted, ["Z:\\root\\Games\\A\\bin\\Real.exe"]), "100")

    def test_folder_matching_is_anchored_and_maps_bionic_binds(self):
        game = T["Game"]("/Games/Foo/Launch.cmd")
        self.assertIsNone(self.pid(game, ["Z:\\data\\backup\\Games\\Foo\\bin\\x.exe"]))
        self.assertIsNone(self.pid(game, ["Z:\\data\\pfx\\drive_c\\Games\\Foo\\bin\\x.exe"]))
        self.assertIsNone(self.pid(game, ["Z:\\mygames\\Foo\\bin\\x.exe"]))
        self.assertEqual(self.pid(game, ["Z:\\Games\\Foo\\bin\\x.exe"]), "100")

        binds = "/storage/emulated/0:/root/Storage|/storage/emulated/0/Games:/root/Storage/Games"
        with mock.patch.dict(os.environ, {"DDNATV_BINDS": binds, "DDNATV_ROOT": "/data/user/0/app/files/rootfs"}):
            script_game = T["Game"]("/root/Storage/Games/Game/scripts/Launch.cmd", root="/root/Storage/Games/Game")
            self.assertEqual(self.pid(script_game, ["Z:\\storage\\emulated\\0\\Games\\Game\\bin\\Real.exe"]), "100")
            self.assertEqual(self.pid(script_game, ["Z:\\root\\Storage\\Games\\Game\\bin\\Real.exe"]), "100")

            launcher_game = T["Game"]("/root/Storage/Games/Game/Launcher.exe", ["/root/Storage/Games/Game/Trainer.exe"])
            self.assertEqual(self.pid(launcher_game, ["Z:\\storage\\emulated\\0\\Games\\Game\\Launcher.exe"]), "100")
            self.assertEqual(self.pid(launcher_game, ["Z:\\storage\\emulated\\0\\Games\\Game\\bin\\Real.exe"]), "100")

    def test_mapped_wine_drives_resolve_through_prefix_dosdevices(self):
        with tempfile.TemporaryDirectory() as compat:
            dos = os.path.join(compat, "pfx", "dosdevices")
            os.makedirs(dos)
            os.symlink("/root/.local/share/Steam", os.path.join(dos, "s:"))
            os.symlink("/root/OtherSteam", os.path.join(dos, "t:"))

            game = T["Game"]("/root/.local/share/Steam/steamapps/common/Game/Launcher.exe")
            self.assertEqual(self.pid(game, ["Z:\\root\\.local\\share\\Steam\\steamapps\\common\\Game\\Launcher.exe"]), "100")

            listing, table = processes(["S:\\steamapps\\common\\Game\\bin\\Real.exe"])
            with listing, table, mock.patch.dict(G, {"environment": lambda pid: {"STEAM_COMPAT_DATA_PATH": compat}}):
                self.assertEqual(game.pid(), "100")

            listing, table = processes(["T:\\steamapps\\common\\Game\\bin\\Real.exe"])
            with listing, table, mock.patch.dict(G, {"environment": lambda pid: {"STEAM_COMPAT_DATA_PATH": compat}}):
                self.assertIsNone(game.pid())


class MarkTest(unittest.TestCase):
    def test_droiddeck_bionic_keeps_the_mark(self):
        launch = (Path(__file__).resolve().parents[1] / "bionic-runtime/tool/launch.sh").read_text()
        self.assertTrue(G["MARK"].startswith("STEAM_COMPAT_"))
        self.assertIn("|STEAM_COMPAT_*)", launch)


class StartTest(unittest.TestCase):
    def start(self, children, entry, *more):
        calls = []

        def popen(argv, **options):
            calls.append((argv, options["env"]))
            return children[min(len(calls), len(children)) - 1]
        with mock.patch("subprocess.Popen", side_effect=popen), mock.patch("os.path.isfile", return_value=True), \
             mock.patch("time.sleep"):
            return G["start"](entry, *more), calls

    def test_a_trainer_joins_its_game_with_its_arguments_and_settings(self):
        runs = mock.Mock(wait=mock.Mock(side_effect=subprocess.TimeoutExpired("trainer", 2)))
        child, calls = self.start([runs], {"exe": "/root/Games/Game/Trainer.exe", "args": "-hotkeys", "app": 2147483648,
                                           "dir": "/root/Games/Game"}, "/data/1", {"PROTON_NO_ESYNC": "1"})
        self.assertIs(child, runs)
        self.assertEqual(calls[0][0], [
            G["RUNNER"], "--attach", "2147483648", "--compatdata", "/data/1", "--dir", "/root/Games/Game",
            "--", "/root/Games/Game/Trainer.exe", "-hotkeys",
        ])
        self.assertEqual(calls[0][1]["PROTON_NO_ESYNC"], "1")

    def test_one_that_fails_at_once_is_tried_again(self):
        runs = mock.Mock(wait=mock.Mock(side_effect=subprocess.TimeoutExpired("trainer", 2)))
        child, calls = self.start([mock.Mock(wait=mock.Mock(return_value=1)), runs], {"exe": "/g/Trainer.exe", "app": "1"})
        self.assertIs(child, runs)
        self.assertEqual(len(calls), 2)

    def test_the_games_prefix_and_proton_settings_are_taken_from_its_process(self):
        found = {"STEAM_COMPAT_DATA_PATH": "/data/1", "PROTON_NO_FSYNC": "1", "PATH": "/bin"}
        with mock.patch.dict(G, {"environment": lambda pid: found}):
            self.assertEqual(G["joined"]("7"), ("/data/1", {"PROTON_NO_FSYNC": "1"}))

    def test_a_trainer_does_not_outlive_its_game(self):
        mark = {**os.environ, G["MARK"]: str(os.getpid())}
        child = subprocess.Popen(["sleep", "60"], env=mark)
        other = subprocess.Popen(["sleep", "60"], env={**os.environ, G["MARK"]: "1"})
        try:
            G["stop"]()
            self.assertIsNotNone(child.wait(5))
            self.assertIsNone(other.poll())
        finally:
            other.kill()
            other.wait()

    def test_a_program_the_trainer_left_behind_ends_too(self):
        mark = {**os.environ, G["MARK"]: str(os.getpid())}
        with subprocess.Popen(["sh", "-c", "setsid sleep 60 >/dev/null 2>&1 & echo $!"], env=mark,
                              stdout=subprocess.PIPE, text=True) as starter:
            starter.stdout.readline()
        self.assertEqual(starter.returncode, 0)
        for _ in range(50):
            if G["running"]():
                break
            time.sleep(0.05)
        self.assertTrue(G["running"]())
        G["stop"]()
        self.assertEqual(G["running"](), [])


class MainTest(unittest.TestCase):
    def run_list(self, entries, lasts=True):
        with tempfile.TemporaryDirectory() as folder:
            listing = os.path.join(folder, "trainers.json")
            Path(listing).write_text(json.dumps(entries))
            started, stopped = [], []

            def stop():
                stopped.append(len(started))
            alive = iter(["7"] * 4)

            class Game:
                name = "game.exe"

                def __init__(self, path, trainers, root=None):
                    pass

                def wait(self, seconds):
                    return next(alive, None)

                def pid(self):
                    return next(alive, None)

                def lasts(self, seconds):
                    return lasts
            with mock.patch("os.access", return_value=True), mock.patch("time.sleep"), \
                 mock.patch.dict(os.environ, {"DD_LAUNCH_DIR": folder}), \
                 mock.patch.dict(G, {"Game": Game, "joined": lambda pid: ("", {}), "stop": stop, "running": lambda: list(started),
                                     "start": lambda entry, *more: started.append(entry["exe"])}):
                self.assertEqual(G["main"]([listing, GAME]), 0)
            return started, stopped

    def test_they_start_in_order_and_end_with_the_game(self):
        self.assertEqual(self.run_list([{"exe": "/g/A.exe", "delay": 0, "app": "1"}, "junk", {"exe": "/g/B.exe", "delay": 0, "app": "1"}]),
                         (["/g/A.exe", "/g/B.exe"], [2]))

    def test_none_start_once_the_game_is_gone(self):
        self.assertEqual(self.run_list([{"exe": "/g/A.exe", "app": "1"}], lasts=False), ([], [0]))

    def test_main_uses_install_root_separate_from_dir_and_keeps_prefixes_isolated(self):
        with tempfile.TemporaryDirectory() as folder:
            listing = os.path.join(folder, "trainers.json")
            entries = [{
                "exe": "/root/Games/A/Trainer.exe",
                "delay": 0,
                "app": "1",
                "dir": "/root/Games/A/scripts",
                "root": "/root/Games/A",
            }]
            Path(listing).write_text(json.dumps(entries))
            started = []
            procs = {
                "100": ["Z:\\root\\Games\\A\\bin\\Real.exe"],
                "101": ["Z:\\root\\Games\\B\\bin\\Other.exe"],
            }
            envs = {
                "100": {"STEAM_COMPAT_DATA_PATH": "/prefix/A"},
                "101": {"STEAM_COMPAT_DATA_PATH": "/prefix/B"},
            }
            with mock.patch("os.access", return_value=True), mock.patch("time.sleep"), \
                 mock.patch.multiple("os", listdir=lambda path: list(procs)), \
                 mock.patch.dict(os.environ, {"DD_LAUNCH_DIR": folder}), \
                 mock.patch.dict(G, {
                     "arguments": lambda pid: procs[pid],
                     "environment": lambda pid: envs.get(pid, {}),
                     "POLL": 0.01,
                     "GONE": 0.01,
                     "stop": lambda: None,
                     "running": lambda: [],
                     "start": lambda entry, prefix, settings: started.append((entry["exe"], entry["dir"], prefix)),
                 }):
                self.assertEqual(G["main"]([listing, "/root/Games/A/scripts/Launch.cmd"]), 0)
            self.assertEqual(started, [("/root/Games/A/Trainer.exe", "/root/Games/A/scripts", "/prefix/A")])

    def test_script_setup_helper_gap_does_not_abort_before_real_game_appears(self):
        with tempfile.TemporaryDirectory() as folder:
            listing = os.path.join(folder, "trainers.json")
            entries = [{"exe": "/root/Games/A/Trainer.exe", "delay": 1, "app": "1", "dir": "/root/Games/A", "root": "/root/Games/A"}]
            Path(listing).write_text(json.dumps(entries))
            started = []
            waits = iter(["100", "200"])
            lasts_results = iter([False, True])
            current_pid = iter(["200", None])

            class ScriptGame:
                name = "launch.cmd"
                script = True

                def __init__(self, path, trainers, root=None):
                    pass

                def wait(self, seconds):
                    return next(waits, None)

                def pid(self):
                    return next(current_pid, None)

                def lasts(self, seconds):
                    return next(lasts_results, False)

            with mock.patch("os.access", return_value=True), mock.patch("time.sleep"), \
                 mock.patch.dict(os.environ, {"DD_LAUNCH_DIR": folder}), \
                 mock.patch.dict(G, {
                     "Game": ScriptGame,
                     "joined": lambda pid: ("/prefix/" + str(pid), {}),
                     "stop": lambda: None,
                     "running": lambda: [],
                     "start": lambda entry, prefix, settings: started.append((entry["exe"], prefix)),
                 }):
                self.assertEqual(G["main"]([listing, "/root/Games/A/Launch.cmd"]), 0)
            self.assertEqual(started, [("/root/Games/A/Trainer.exe", "/prefix/200")])

    def test_failed_first_trainer_keeps_script_startup_gap_tolerance_for_next(self):
        with tempfile.TemporaryDirectory() as folder:
            listing = os.path.join(folder, "trainers.json")
            entries = [
                {"exe": "/root/Games/A/Missing.exe", "delay": 0, "app": "1", "dir": "/root/Games/A", "root": "/root/Games/A"},
                {"exe": "/root/Games/A/RealTrainer.exe", "delay": 1, "app": "1", "dir": "/root/Games/A", "root": "/root/Games/A"},
            ]
            Path(listing).write_text(json.dumps(entries))
            started = []
            waits = iter(["100", "200"])
            lasts_results = iter([True, False, True])
            current_pid = iter(["100", "200", None])

            class ScriptGame:
                name = "launch.cmd"
                script = True

                def __init__(self, path, trainers, root=None):
                    pass

                def wait(self, seconds):
                    return next(waits, None)

                def pid(self):
                    return next(current_pid, None)

                def lasts(self, seconds):
                    return next(lasts_results, False)

            def fake_start(entry, prefix, settings):
                if entry["exe"].endswith("Missing.exe"):
                    return None
                started.append((entry["exe"], prefix))
                return True

            with mock.patch("os.access", return_value=True), mock.patch("time.sleep"), \
                 mock.patch.dict(os.environ, {"DD_LAUNCH_DIR": folder}), \
                 mock.patch.dict(G, {
                     "Game": ScriptGame,
                     "joined": lambda pid: ("/prefix/" + str(pid), {}),
                     "stop": lambda: None,
                     "running": lambda: [],
                     "start": fake_start,
                 }):
                self.assertEqual(G["main"]([listing, "/root/Games/A/Launch.cmd"]), 0)
            self.assertEqual(started, [("/root/Games/A/RealTrainer.exe", "/prefix/200")])


if __name__ == "__main__":
    unittest.main()
