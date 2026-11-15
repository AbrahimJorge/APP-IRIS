import json
import os
import socket
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import MagicMock

import cv2
import numpy as np

from services.camera_service import CameraService
from services.color_dataset import ColorDatasetService
from services.image_service import ImageService
from services.screen_service import (
    AndroidOverlayBridge,
    MobileFloatingOverlay,
    ScreenFloatingService,
)
from views.daltonism_test_view import DaltonismTestView
from views.settings_view import SettingsView
from views.splash_view import SplashView


class TestColorDatasetService(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dataset = ColorDatasetService()
        cls.dataset.load()

    def test_classify_color_method_exists_and_returns_expected_structure(self):
        self.assertTrue(hasattr(self.dataset, "classify_color"))
        self.assertTrue(callable(getattr(self.dataset, "classify_color")))

        family, tone_detail, hex_val = self.dataset.classify_color(135, 206, 235)
        self.assertEqual(family, "Azul Claro")
        self.assertEqual(self.dataset.get_closest_color_name(135, 206, 235), "Sky Blue")
        self.assertIn("Sky Blue", tone_detail)
        self.assertEqual(hex_val.upper(), "#87CEEB")

    def test_documented_color_families_and_dataset_names(self):
        cases = [
            ((135, 206, 235), "Azul Claro", "Sky Blue", "#87CEEB"),
            ((0, 0, 128), "Azul Escuro", "Navy Blue", "#000080"),
            ((34, 139, 34), "Verde", "Forest Green (Web)", "#228B22"),
            ((0, 100, 0), "Verde Escuro", "Pakistan Green", "#006400"),
            ((128, 0, 32), "Vinho Escuro", "Burgundy", "#800020"),
            ((255, 215, 0), "Amarelo", "Gold (Web) (Golden)", "#FFD700"),
            ((255, 165, 0), "Laranja", "Orange (Web Color)", "#FFA500"),
            ((255, 255, 255), "Branco", "White", "#FFFFFF"),
            ((0, 0, 0), "Preto", "Black", "#000000"),
        ]
        for (r, g, b), expected_family, expected_name, expected_hex in cases:
            family, tone_detail, hex_code = self.dataset.classify_color(r, g, b)
            closest_name = self.dataset.get_closest_color_name(r, g, b)
            self.assertEqual(family, expected_family, f"Failed family for RGB {(r, g, b)}")
            self.assertEqual(closest_name, expected_name, f"Failed specific name for RGB {(r, g, b)}")
            self.assertIn(expected_name, tone_detail)
            self.assertEqual(hex_code.upper(), expected_hex)

    def test_invalid_rgb_values_and_missing_dataset_fallback(self):
        # Out-of-bounds and invalid types should be clamped/sanitized safely
        family, tone_detail, hex_code = self.dataset.classify_color(-50, 999, "invalid")
        self.assertIsInstance(family, str)
        self.assertIsInstance(tone_detail, str)
        self.assertTrue(hex_code.startswith("#"))

        # Simulate unloaded/missing dataset (tree = None)
        orig_tree = self.dataset.tree
        orig_loaded = self.dataset.is_loaded
        try:
            self.dataset.tree = None
            self.dataset.is_loaded = False
            self.dataset._load_attempted = True
            fam, spec, hx = self.dataset.classify_color(135, 206, 235)
            self.assertEqual(fam, "Azul Claro")
            self.assertIn("#87CEEB", spec)
            self.assertEqual(hx, "#87CEEB")
        finally:
            self.dataset.tree = orig_tree
            self.dataset.is_loaded = orig_loaded
            self.dataset._load_attempted = True


class TestImageCameraAndScreenServices(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dataset = ColorDatasetService()
        cls.dataset.load()
        cls.image_service = ImageService(cls.dataset)
        cls.camera_service = CameraService(cls.dataset)

    def _create_test_bgr_image(self) -> np.ndarray:
        # 100x100 BGR image:
        # Top half (70 rows): Sky Blue RGB(135, 206, 235) -> BGR(235, 206, 135)
        # Bottom half (30 rows): Forest Green RGB(34, 139, 34) -> BGR(34, 139, 34)
        img = np.zeros((100, 100, 3), dtype=np.uint8)
        img[:70, :] = [235, 206, 135]
        img[70:, :] = [34, 139, 34]
        return img

    def test_image_service_point_and_area_sampling_and_unicode_path(self):
        bgr = self._create_test_bgr_image()
        with tempfile.TemporaryDirectory(prefix="iris_ação_cor_") as tmpdir:
            img_path = os.path.join(tmpdir, "imagem_teste_çãõ.png")
            ok, buf = cv2.imencode(".png", bgr)
            self.assertTrue(ok)
            with open(img_path, "wb") as f:
                f.write(buf.tobytes())

            self.assertIsNotNone(self.image_service.load_image(img_path))

            # Point in top region (Sky Blue)
            pt_top = self.image_service.sample_point(0.5, 0.2)
            self.assertIsNotNone(pt_top)
            self.assertEqual(pt_top["family"], "Azul Claro")
            self.assertEqual(pt_top["specific_name"], "Sky Blue")
            self.assertEqual(pt_top["hex"], "#87CEEB")

            # Point in bottom region (Forest Green)
            pt_bot = self.image_service.sample_point(0.5, 0.85)
            self.assertIsNotNone(pt_bot)
            self.assertEqual(pt_bot["family"], "Verde")
            self.assertEqual(pt_bot["specific_name"], "Forest Green (Web)")
            self.assertEqual(pt_bot["hex"], "#228B22")

            # Full area (70% Sky Blue, 30% Forest Green)
            area_res = self.image_service.sample_area(0.0, 0.0, 1.0, 1.0)
            self.assertGreaterEqual(len(area_res), 2)
            self.assertEqual(area_res[0]["family"], "Azul Claro")
            self.assertEqual(area_res[0]["specific_name"], "Sky Blue")
            self.assertEqual(area_res[0]["hex"], "#87CEEB")
            self.assertAlmostEqual(area_res[0]["pct"], 70.0, delta=2.0)

            self.assertEqual(area_res[1]["family"], "Verde")
            self.assertEqual(area_res[1]["specific_name"], "Forest Green (Web)")
            self.assertEqual(area_res[1]["hex"], "#228B22")
            self.assertAlmostEqual(area_res[1]["pct"], 30.0, delta=2.0)

    def test_camera_service_point_and_area_sampling(self):
        bgr = self._create_test_bgr_image()
        self.camera_service.current_frame = bgr

        pt = self.camera_service.sample_point(0.25, 0.25)
        self.assertIsNotNone(pt)
        self.assertEqual(pt["family"], "Azul Claro")
        self.assertEqual(pt["specific_name"], "Sky Blue")
        self.assertEqual(pt["hex"], "#87CEEB")

        area = self.camera_service.sample_area(0.0, 0.0, 1.0, 1.0)
        self.assertGreaterEqual(len(area), 2)
        self.assertEqual(area[0]["family"], "Azul Claro")
        self.assertAlmostEqual(area[0]["pct"], 70.0, delta=2.0)
        self.assertEqual(area[1]["family"], "Verde")
        self.assertAlmostEqual(area[1]["pct"], 30.0, delta=2.0)

    def test_screen_service_and_mobile_overlay_classification(self):
        mock_page = MagicMock()
        mock_page.width = 380
        mock_page.height = 800
        mock_page.overlay = []
        screen_service = ScreenFloatingService(mock_page, self.dataset)

        # Single pixel classification
        px = screen_service.classify_screen_pixel(128, 0, 32)
        self.assertEqual(px["family"], "Vinho Escuro")
        self.assertEqual(px["specific_name"], "Burgundy")
        self.assertEqual(px["hex"], "#800020")

        # Area classification from list of RGB triples (as sent by Android native bridge)
        rgb_list = [[135, 206, 235]] * 60 + [[255, 215, 0]] * 40
        area = screen_service.classify_screen_area(rgb_list)
        self.assertEqual(len(area), 2)
        self.assertEqual(area[0]["family"], "Azul Claro")
        self.assertEqual(area[0]["specific_name"], "Sky Blue")
        self.assertAlmostEqual(area[0]["pct"], 60.0, delta=1.0)
        self.assertEqual(area[1]["family"], "Amarelo")
        self.assertEqual(area[1]["specific_name"], "Gold (Web) (Golden)")
        self.assertAlmostEqual(area[1]["pct"], 40.0, delta=1.0)

        # Normalized sample_point and sample_area on a synthetic screen RGB buffer
        screen_rgb = np.zeros((100, 100, 3), dtype=np.uint8)
        screen_rgb[:60, :] = [135, 206, 235]
        screen_rgb[60:, :] = [255, 215, 0]
        pt_norm = screen_service.sample_point(0.5, 0.3, screen_rgb=screen_rgb)
        self.assertEqual(pt_norm["family"], "Azul Claro")
        area_norm = screen_service.sample_area(0.0, 0.0, 1.0, 1.0, screen_rgb=screen_rgb)
        self.assertEqual(area_norm[0]["family"], "Azul Claro")
        self.assertAlmostEqual(area_norm[0]["pct"], 60.0, delta=2.0)

        # Verify MobileFloatingOverlay instantiates cleanly
        mobile_overlay = MobileFloatingOverlay(mock_page, screen_service)
        self.assertIsNotNone(mobile_overlay)

    def test_android_overlay_bridge_ipc_protocol(self):
        """Verify end-to-end TCP IPC between AndroidOverlayBridge and a mock native Android server."""
        received_commands = []
        point_result_event = threading.Event()
        area_result_event = threading.Event()

        server_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server_sock.bind(("127.0.0.1", 0))
        port = server_sock.getsockname()[1]
        server_sock.listen(1)

        def mock_android_server():
            try:
                conn, _ = server_sock.accept()
                conn_file = conn.makefile("r", encoding="utf-8")
                for line in conn_file:
                    msg = json.loads(line.strip())
                    received_commands.append(msg)
                    cmd = msg.get("cmd")
                    if cmd == "check_permissions":
                        resp = {
                            "event": "permissions_status",
                            "overlay": True,
                            "media_projection": True,
                        }
                        conn.sendall((json.dumps(resp) + "\n").encode("utf-8"))
                    elif cmd == "start":
                        # Simulate user tapping a Sky Blue pixel in another Android app
                        ev_px = {
                            "event": "pixel_sampled",
                            "r": 135,
                            "g": 206,
                            "b": 235,
                            "x": 200,
                            "y": 400,
                        }
                        conn.sendall((json.dumps(ev_px) + "\n").encode("utf-8"))
                    elif cmd == "result_single":
                        point_result_event.set()
                        # Now simulate user selecting an area in another Android app
                        ev_area = {
                            "event": "area_sampled",
                            "pixels": [[135, 206, 235]] * 75 + [[0, 0, 128]] * 25,
                        }
                        conn.sendall((json.dumps(ev_area) + "\n").encode("utf-8"))
                    elif cmd == "result_area":
                        area_result_event.set()
                        break
                conn.close()
            finally:
                server_sock.close()

        t = threading.Thread(target=mock_android_server, daemon=True)
        t.start()

        mock_page = MagicMock()
        mock_page.width = 380
        mock_page.height = 800
        mock_page.overlay = []
        screen_service = ScreenFloatingService(mock_page, self.dataset)

        bridge = AndroidOverlayBridge(screen_service)
        bridge.port = port
        screen_service.android_bridge = bridge

        self.assertTrue(bridge.connect())
        perms = bridge.check_permissions(timeout=2.0)
        self.assertEqual(perms, {"available": True, "overlay": True, "media_projection": True})

        bridge.start_overlay()
        self.assertTrue(point_result_event.wait(timeout=3.0))
        self.assertTrue(area_result_event.wait(timeout=3.0))
        bridge.shutdown()

        point_cmds = [c for c in received_commands if c.get("cmd") == "result_single"]
        self.assertEqual(len(point_cmds), 1)
        self.assertEqual(point_cmds[0]["family"], "Azul Claro")
        self.assertEqual(point_cmds[0]["specific_name"], "Sky Blue")
        self.assertEqual(point_cmds[0]["hex"], "#87CEEB")

        area_cmds = [c for c in received_commands if c.get("cmd") == "result_area"]
        self.assertEqual(len(area_cmds), 1)
        self.assertEqual(area_cmds[0]["colors"][0]["family"], "Azul Claro")
        self.assertEqual(area_cmds[0]["colors"][0]["pct"], 75.0)
        self.assertEqual(area_cmds[0]["colors"][1]["family"], "Azul Escuro")
        self.assertEqual(area_cmds[0]["colors"][1]["pct"], 25.0)


class TestViewsAndBuildConfiguration(unittest.TestCase):
    def test_splash_settings_and_daltonism_views_build_properly(self):
        mock_page = MagicMock()
        mock_page.width = 400
        mock_page.height = 800
        mock_page.overlay = []
        mock_page.platform = MagicMock()
        mock_page.platform.value = "android"

        splash = SplashView(mock_page)
        self.assertEqual(splash.route, "/splash")
        self.assertEqual(splash.bgcolor, "#F5F7FA")

        settings_view = SettingsView(mock_page)
        self.assertEqual(settings_view.route, "/settings")

        daltonism_view = DaltonismTestView(mock_page)
        self.assertEqual(daltonism_view.route, "/daltonism_test")

    def test_native_template_and_icons_exist(self):
        root = Path(__file__).resolve().parent.parent
        self.assertTrue((root / "assets" / "logo.png").is_file())
        self.assertTrue((root / "assets" / "icon.png").is_file())
        self.assertTrue((root / "assets" / "icon_android.png").is_file())
        self.assertTrue((root / "flutter_template" / "build" / "cookiecutter.json").is_file())

        kt_tpl = (
            root
            / "flutter_template"
            / "build"
            / "{{cookiecutter.out_dir}}"
            / "android"
            / "app"
            / "src"
            / "main"
            / "kotlin"
            / "{{ cookiecutter.kotlin_dir }}"
        )
        self.assertTrue((kt_tpl / "MainActivity.kt").is_file())
        self.assertTrue((kt_tpl / "IrisOverlayServer.kt").is_file())
        self.assertTrue((kt_tpl / "FloatingOverlayService.kt").is_file())


if __name__ == "__main__":
    unittest.main()
