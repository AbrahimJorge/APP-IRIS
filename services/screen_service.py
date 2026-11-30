import asyncio
import ctypes
import io
import json
import os
import socket
import threading
import time
from collections import Counter
import numpy as np
import flet as ft

try:
    from PIL import Image
except (ImportError, Exception):
    Image = None

try:
    import tkinter as tk
    from PIL import ImageTk, ImageGrab
    from pynput import mouse
    import mss
    DESKTOP_SCREEN_AVAILABLE = True
except (ImportError, Exception):
    tk = None
    ImageTk = None
    ImageGrab = None
    mouse = None
    mss = None
    DESKTOP_SCREEN_AVAILABLE = False

from services.color_dataset import ColorDatasetService
from services.i18n_service import I18nService
from services.constants.screen_constants import *


if hasattr(ctypes, "windll"):
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def _make_window_click_through(win):
    """Torna a janela 100% transparente a eventos de mouse (Windows Desktop)."""
    if not hasattr(ctypes, "windll") or not win:
        return
    try:
        win.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(win.winfo_id())
        if not hwnd:
            hwnd = win.winfo_id()
        style = ctypes.windll.user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
        ctypes.windll.user32.SetWindowLongW(hwnd, GWL_EXSTYLE, style | WS_EX_TRANSPARENT | WS_EX_LAYERED)
    except Exception:
        pass


class MobileFloatingOverlay:
    """
    Menu Flutuante sobreposto em Flet (page.overlay) para fallback de desenvolvimento/preview.
    Permite arrastar o olho do IRIS, expandir opções (Clique, Seleção e Desativar)
    e identificar cores de pontos e áreas com retorno em tempo real.
    """
    def __init__(self, page: ft.Page, service):
        self.page = page
        self.service = service
        self.dataset = service.dataset
        self.i18n = service.i18n

        pw = float(getattr(page, "width", 380) or 380)
        self.btn_size = 52
        self.dock_side = "right"
        self.btn_y = 220.0
        self.btn_x = pw - self.btn_size - 6.0
        self.is_menu_open = False
        self.mode = None
        self.cached_image = None
        self.sel_start = None
        self.sel_cur = None
        self.is_mounted = False

        self._build_controls()

    def _build_controls(self):
        # 1. Mira de precisão (Círculo com ponto central, exatamente como no protótipo)
        self.reticle_ring = ft.Container(
            width=28,
            height=28,
            border_radius=14,
            border=ft.Border.all(2.0, "#FFFFFF"),
            shadow=ft.BoxShadow(
                blur_radius=5,
                spread_radius=1,
                color="#00000066",
            ),
            alignment=ft.Alignment.CENTER,
            content=ft.Container(
                width=4,
                height=4,
                border_radius=2,
                bgcolor="#FFFFFF",
            ),
            visible=False,
        )

        # 2. Retângulo de seleção de área
        self.selection_box = ft.Container(
            border_radius=8,
            border=ft.Border.all(2, "#38BDF8"),
            bgcolor="#38BDF822",
            visible=False,
        )

        # 3. Camada de inspeção em tela cheia (quase transparente para capturar toques)
        self.inspection_layer = ft.Container(
            left=0,
            top=0,
            right=0,
            bottom=0,
            visible=False,
            content=ft.Stack(
                controls=[
                    ft.GestureDetector(
                        left=0,
                        top=0,
                        right=0,
                        bottom=0,
                        on_tap_up=self._on_inspection_tap,
                        on_pan_start=self._on_inspection_pan_start,
                        on_pan_update=self._on_inspection_pan_update,
                        on_pan_end=self._on_inspection_pan_end,
                        content=ft.Container(
                            bgcolor="#00000005",
                        ),
                    ),
                    self.selection_box,
                    self.reticle_ring,
                ]
            ),
        )

        # 4. Botão Flutuante (Olho do IRIS com docking na borda da tela)
        self.floating_btn = ft.Container(
            left=self.btn_x,
            top=self.btn_y,
            width=self.btn_size,
            height=self.btn_size,
            border_radius=self.btn_size // 2,
            bgcolor="#0B132B",
            border=ft.Border.all(1.5, "#38BDF8"),
            shadow=ft.BoxShadow(
                blur_radius=10,
                spread_radius=1,
                color="#55000000",
                offset=ft.Offset(0, 3),
            ),
            alignment=ft.Alignment.CENTER,
            content=ft.GestureDetector(
                on_pan_update=self._on_btn_pan_update,
                on_pan_end=self._on_btn_pan_end,
                on_tap=lambda _: self.toggle_options(),
                content=ft.Container(
                    alignment=ft.Alignment.CENTER,
                    content=ft.Image(
                        src="floating_eye.png",
                        width=36,
                        height=36,
                        fit=ft.BoxFit.CONTAIN,
                    ),
                ),
            ),
        )

        # 5. Menu Popup de Opções (Clique, Seleção e Desativar)
        self.opt_clique_title = ft.Text(self.i18n.t("tab_clique", "Clique"), size=13.5, weight=ft.FontWeight.W_700, color="#1E293B")
        self.opt_clique_desc = ft.Text(self.i18n.t("opt_clique_desc", "Usa o ponto exato da tela."), size=10.5, color="#64748B")
        self.opt_clique = ft.Container(
            border_radius=12,
            padding=ft.Padding.symmetric(horizontal=10, vertical=8),
            ink=True,
            on_click=lambda _: self.set_mode("clique"),
            content=ft.Row(
                spacing=10,
                vertical_alignment=ft.CrossAxisAlignment.CENTER,
                controls=[
                    ft.Container(
                        width=34,
                        height=34,
                        border_radius=10,
                        bgcolor="#F1F5F9",
                        alignment=ft.Alignment.CENTER,
                        content=ft.Icon(
                            ft.Icons.FILTER_CENTER_FOCUS_ROUNDED,
                            color="#1D5CD4",
                            size=18,
                        ),
                    ),
                    ft.Column(
                        spacing=2,
                        tight=True,
                        controls=[
                            self.opt_clique_title,
                            self.opt_clique_desc,
                        ],
                    ),
                ],
            ),
        )

        self.opt_selecao_title = ft.Text(self.i18n.t("tab_selecao", "Seleção"), size=13.5, weight=ft.FontWeight.W_700, color="#1E293B")
        self.opt_selecao_desc = ft.Text(self.i18n.t("opt_selecao_desc", "Marca uma área da tela."), size=10.5, color="#64748B")
        self.opt_selecao = ft.Container(
            border_radius=12,
            padding=ft.Padding.symmetric(horizontal=10, vertical=8),
            ink=True,
            on_click=lambda _: self.set_mode("selecao"),
            content=ft.Row(
                spacing=10,
                vertical_alignment=ft.CrossAxisAlignment.CENTER,
                controls=[
                    ft.Container(
                        width=34,
                        height=34,
                        border_radius=10,
                        bgcolor="#F1F5F9",
                        alignment=ft.Alignment.CENTER,
                        content=ft.Icon(
                            ft.Icons.CROP_FREE_ROUNDED,
                            color="#1D5CD4",
                            size=18,
                        ),
                    ),
                    ft.Column(
                        spacing=2,
                        tight=True,
                        controls=[
                            self.opt_selecao_title,
                            self.opt_selecao_desc,
                        ],
                    ),
                ],
            ),
        )

        self.opt_deactivate_title = ft.Text(self.i18n.t("opt_deactivate_title", "Desativar"), size=13.5, weight=ft.FontWeight.W_700, color="#DC2626")
        self.opt_deactivate_desc = ft.Text(self.i18n.t("opt_deactivate_desc", "Encerra o menu flutuante."), size=10.5, color="#64748B")
        self.opt_deactivate = ft.Container(
            border_radius=12,
            padding=ft.Padding.symmetric(horizontal=10, vertical=8),
            ink=True,
            on_click=lambda _: self.close(),
            content=ft.Row(
                spacing=10,
                vertical_alignment=ft.CrossAxisAlignment.CENTER,
                controls=[
                    ft.Container(
                        width=34,
                        height=34,
                        border_radius=10,
                        bgcolor="#FEF2F2",
                        alignment=ft.Alignment.CENTER,
                        content=ft.Icon(
                            ft.Icons.POWER_SETTINGS_NEW_ROUNDED,
                            color="#DC2626",
                            size=18,
                        ),
                    ),
                    ft.Column(
                        spacing=2,
                        tight=True,
                        controls=[
                            self.opt_deactivate_title,
                            self.opt_deactivate_desc,
                        ],
                    ),
                ],
            ),
        )

        self.options_card = ft.Container(
            visible=False,
            width=220,
            bgcolor="#FFFFFF",
            border=ft.Border.all(1.0, "#E2E8F0"),
            border_radius=16,
            padding=ft.Padding.all(6),
            shadow=ft.BoxShadow(
                blur_radius=16,
                spread_radius=1,
                color="#20000000",
                offset=ft.Offset(0, 4),
            ),
            content=ft.Column(
                spacing=4,
                tight=True,
                controls=[
                    self.opt_clique,
                    ft.Divider(height=1, color="#F1F5F9"),
                    self.opt_selecao,
                    ft.Divider(height=1, color="#F1F5F9"),
                    self.opt_deactivate,
                ],
            ),
        )

        # 6. Card Flutuante de Resultado (Pill idêntico ao protótipo)
        self.pill_swatch = ft.Container(
            width=32,
            height=32,
            border_radius=8,
            bgcolor="#CBD5E1",
            border=ft.Border.all(1.0, "#CBD5E1"),
        )
        self.pill_title = ft.Text("Toque na tela", size=13.5, weight=ft.FontWeight.W_700, color="#1E293B")
        self.pill_detail = ft.Text("Identificar cor do ponto", size=10.5, color="#64748B")
        self.pill_area_content = ft.Column(spacing=4, visible=False)

        self.pill_card = ft.Container(
            visible=False,
            bgcolor="#FFFFFF",
            border=ft.Border.all(1.0, "#E2E8F0"),
            border_radius=14,
            padding=ft.Padding.symmetric(horizontal=12, vertical=8),
            shadow=ft.BoxShadow(
                blur_radius=12,
                spread_radius=0,
                color="#1E000000",
                offset=ft.Offset(0, 3),
            ),
            content=ft.Column(
                tight=True,
                spacing=6,
                controls=[
                    ft.Row(
                        spacing=10,
                        tight=True,
                        vertical_alignment=ft.CrossAxisAlignment.CENTER,
                        controls=[
                            self.pill_swatch,
                            ft.Column(
                                spacing=1,
                                tight=True,
                                controls=[
                                    self.pill_title,
                                    self.pill_detail,
                                ],
                            ),
                            ft.IconButton(
                                icon=ft.Icons.CLOSE_ROUNDED,
                                icon_size=16,
                                padding=ft.Padding.all(2),
                                on_click=lambda _: self.deactivate_mode(),
                            ),
                        ],
                    ),
                    self.pill_area_content,
                ],
            ),
        )

    def _on_btn_pan_update(self, e: ft.DragUpdateEvent):
        self.btn_x += getattr(e, "delta_x", 0) or 0
        self.btn_y += getattr(e, "delta_y", 0) or 0
        pw = float(getattr(self.page, "width", 380) or 380)
        ph = float(getattr(self.page, "height", 800) or 800)
        self.btn_x = max(6.0, min(pw - self.btn_size - 6.0, self.btn_x))
        self.btn_y = max(30.0, min(ph - self.btn_size - 40.0, self.btn_y))
        self.floating_btn.left = self.btn_x
        self.floating_btn.top = self.btn_y
        self._reposition_options()
        self._reposition_pill()
        try:
            self.page.update()
        except Exception:
            pass

    def _on_btn_pan_end(self, e: ft.DragEndEvent):
        pw = float(getattr(self.page, "width", 380) or 380)
        if self.btn_x > pw / 2:
            self.btn_x = pw - self.btn_size - 6.0
            self.dock_side = "right"
        else:
            self.btn_x = 6.0
            self.dock_side = "left"
        self.floating_btn.left = self.btn_x
        self._reposition_options()
        self._reposition_pill()
        try:
            self.page.update()
        except Exception:
            pass

    def _reposition_options(self):
        pw = float(getattr(self.page, "width", 380) or 380)
        ph = float(getattr(self.page, "height", 800) or 800)
        if self.dock_side == "right":
            self.options_card.left = max(10.0, self.btn_x - 230.0)
        else:
            self.options_card.left = min(pw - 230.0, self.btn_x + self.btn_size + 10.0)
        self.options_card.top = max(40.0, min(ph - 220.0, self.btn_y - 10.0))

    def _reposition_pill(self):
        pw = float(getattr(self.page, "width", 380) or 380)
        ph = float(getattr(self.page, "height", 800) or 800)
        if self.dock_side == "right":
            self.pill_card.left = max(10.0, self.btn_x - 220.0)
        else:
            self.pill_card.left = min(pw - 220.0, self.btn_x + self.btn_size + 10.0)
        self.pill_card.top = max(40.0, min(ph - 120.0, self.btn_y - 4.0))

    def toggle_options(self, force: bool | None = None):
        if force is not None:
            self.is_menu_open = force
        else:
            self.is_menu_open = not self.is_menu_open

        self._reposition_options()
        self.options_card.visible = self.is_menu_open
        try:
            self.page.update()
        except Exception:
            pass

    def set_mode(self, new_mode: str):
        if self.mode == new_mode:
            self.deactivate_mode()
            return

        self.mode = new_mode
        self.is_menu_open = False
        self.options_card.visible = False
        self.reticle_ring.visible = False
        self.selection_box.visible = False
        self._reposition_pill()
        self.pill_card.visible = True

        if new_mode == "clique":
            self.pill_swatch.visible = True
            self.pill_area_content.visible = False
            self.pill_title.value = self.i18n.t("waiting_click", "Toque na tela")
            self.pill_detail.value = self.i18n.t("waiting_click_desc", "Identificar cor do ponto")
            self.opt_clique.bgcolor = "#EEF4FE"
            self.opt_selecao.bgcolor = None
        else:
            self.pill_swatch.visible = False
            self.pill_area_content.visible = False
            self.pill_title.value = self.i18n.t("select_area_hint", "Selecione uma área")
            self.pill_detail.value = self.i18n.t("drag_hint", "Arraste na tela para listar")
            self.opt_clique.bgcolor = None
            self.opt_selecao.bgcolor = "#EEF4FE"

        self.inspection_layer.visible = True
        try:
            self.page.update()
        except Exception:
            pass

        async def _snapshot():
            try:
                self.inspection_layer.visible = False
                self.pill_card.visible = False
                self.options_card.visible = False
                try:
                    self.page.update()
                except Exception:
                    pass
                await asyncio.sleep(0.04)
                png_bytes = await self.page.take_screenshot()
                if png_bytes and Image:
                    self.cached_image = Image.open(io.BytesIO(png_bytes)).convert("RGB")
            except Exception as e:
                print(f"Aviso screenshot Flet overlay: {e}")
            finally:
                self.inspection_layer.visible = True
                self.pill_card.visible = True
                try:
                    self.page.update()
                except Exception:
                    pass

        if hasattr(self.page, "run_task"):
            self.page.run_task(_snapshot)
        elif self.page and hasattr(self.page, "loop") and self.page.loop:
            asyncio.run_coroutine_threadsafe(_snapshot(), self.page.loop)

    def deactivate_mode(self):
        self.mode = None
        self.inspection_layer.visible = False
        self.pill_card.visible = False
        self.reticle_ring.visible = False
        self.selection_box.visible = False
        self.opt_clique.bgcolor = None
        self.opt_selecao.bgcolor = None
        try:
            self.page.update()
        except Exception:
            pass

    def _on_inspection_tap(self, e: ft.TapEvent):
        if self.mode != "clique":
            return
        pos = getattr(e, "local_position", None)
        if pos is not None and hasattr(pos, "x") and hasattr(pos, "y"):
            x, y = float(pos.x), float(pos.y)
        elif hasattr(e, "local_x") and e.local_x is not None:
            x, y = float(e.local_x), float(e.local_y)
        else:
            return

        sampled = self._sample_pixel_at(x, y)
        if sampled is None:
            return
        r, g, b = sampled

        self.reticle_ring.left = max(0.0, x - 14.0)
        self.reticle_ring.top = max(0.0, y - 14.0)
        self.reticle_ring.visible = True

        family, tone_detail, hex_code = self.dataset.classify_color(r, g, b)

        self.pill_swatch.visible = True
        self.pill_swatch.bgcolor = hex_code
        self.pill_title.value = self.i18n.translate_color(family)
        self.pill_detail.value = tone_detail
        self._reposition_pill()
        try:
            self.page.update()
        except Exception:
            pass

    def _on_inspection_pan_start(self, e: ft.DragStartEvent):
        if self.mode != "selecao":
            return
        pos = getattr(e, "local_position", None)
        if pos is not None and hasattr(pos, "x") and hasattr(pos, "y"):
            x, y = float(pos.x), float(pos.y)
        elif hasattr(e, "local_x") and e.local_x is not None:
            x, y = float(e.local_x), float(e.local_y)
        else:
            return
        self.sel_start = (x, y)
        self.sel_cur = (x, y)
        self._update_sel_box()

    def _on_inspection_pan_update(self, e: ft.DragUpdateEvent):
        if self.mode != "selecao" or not self.sel_start:
            return
        pos = getattr(e, "local_position", None)
        if pos is not None and hasattr(pos, "x") and hasattr(pos, "y"):
            x, y = float(pos.x), float(pos.y)
        elif hasattr(e, "local_x") and e.local_x is not None:
            x, y = float(e.local_x), float(e.local_y)
        else:
            return
        self.sel_cur = (x, y)
        self._update_sel_box()

    def _update_sel_box(self):
        if not self.sel_start or not self.sel_cur:
            return
        x0, y0 = self.sel_start
        x1, y1 = self.sel_cur
        left = min(x0, x1)
        top = min(y0, y1)
        w = max(10.0, abs(x1 - x0))
        h = max(10.0, abs(y1 - y0))
        self.selection_box.left = left
        self.selection_box.top = top
        self.selection_box.width = w
        self.selection_box.height = h
        self.selection_box.visible = True
        try:
            self.page.update()
        except Exception:
            pass

    def _on_inspection_pan_end(self, e: ft.DragEndEvent):
        if self.mode != "selecao" or not self.sel_start or not self.sel_cur:
            return
        x0, y0 = self.sel_start
        x1, y1 = self.sel_cur
        self._sample_area_colors(x0, y0, x1, y1)

    def _sample_pixel_at(self, x: float, y: float) -> tuple[int, int, int] | None:
        if self.cached_image:
            try:
                pw = float(getattr(self.page, "width", 380) or 380)
                ph = float(getattr(self.page, "height", 800) or 800)
                iw, ih = self.cached_image.size
                px = max(0, min(int(x * iw / pw), iw - 1))
                py = max(0, min(int(y * ih / ph), ih - 1))
                pix = self.cached_image.getpixel((px, py))
                if isinstance(pix, (tuple, list)) and len(pix) >= 3:
                    return int(pix[0]), int(pix[1]), int(pix[2])
                elif isinstance(pix, (int, float)):
                    val = int(pix)
                    return val, val, val
            except Exception:
                pass

        if hasattr(self.service, "_grab_screen_pixel"):
            try:
                val = self.service._grab_screen_pixel(int(x), int(y))
                if val is not None:
                    return val
            except Exception:
                pass

        return None

    def _sample_area_colors(self, x0: float, y0: float, x1: float, y1: float):
        if not self.cached_image:
            return
        try:
            pw = float(getattr(self.page, "width", 380) or 380)
            ph = float(getattr(self.page, "height", 800) or 800)
            iw, ih = self.cached_image.size

            rx0 = max(0, min(int(min(x0, x1) * iw / pw), iw - 1))
            rx1 = max(0, min(int(round(max(x0, x1) * iw / pw)), iw))
            ry0 = max(0, min(int(min(y0, y1) * ih / ph), ih - 1))
            ry1 = max(0, min(int(round(max(y0, y1) * ih / ph)), ih))

            if (rx1 - rx0) < 5 or (ry1 - ry0) < 5:
                return

            cropped = self.cached_image.crop((rx0, ry0, rx1, ry1))
            arr = np.array(cropped)
            if arr.ndim == 3 and arr.shape[2] >= 3:
                pixels_rgb = arr[:, :, :3].reshape(-1, 3).astype(np.int32)
                top_colors = self.service.classify_screen_area(pixels_rgb, max_colors=4)

                if top_colors:
                    self.pill_title.value = f"Área: {len(top_colors)} cores"
                    self.pill_detail.value = "Cores na seleção"
                    self.pill_swatch.visible = False
                    self.pill_area_content.controls = [
                        ft.Row(
                            alignment=ft.MainAxisAlignment.SPACE_BETWEEN,
                            controls=[
                                ft.Row(
                                    spacing=8,
                                    controls=[
                                        ft.Container(
                                            width=16,
                                            height=16,
                                            border_radius=4,
                                            bgcolor=c["hex"],
                                            border=ft.Border.all(1, "#CBD5E1"),
                                        ),
                                        ft.Text(
                                            f"{c['name']} · {c['specific_name']} ({c['hex']})",
                                            size=11,
                                            weight=ft.FontWeight.W_600,
                                        ),
                                    ],
                                ),
                                ft.Container(
                                    padding=ft.Padding.symmetric(horizontal=6, vertical=2),
                                    border_radius=6,
                                    bgcolor="#EEF4FE",
                                    content=ft.Text(
                                        f"{c['pct']:.0f}%",
                                        size=10,
                                        weight=ft.FontWeight.W_700,
                                        color="#1D5CD4",
                                    ),
                                ),
                            ],
                        )
                        for c in top_colors
                    ]
                    self.pill_area_content.visible = True
                    self._reposition_pill()
                    try:
                        self.page.update()
                    except Exception:
                        pass
        except Exception as e:
            print(f"Erro analisando área overlay: {e}")

    def show(self):
        if not self.is_mounted:
            if self.inspection_layer not in self.page.overlay:
                self.page.overlay.append(self.inspection_layer)
            if self.options_card not in self.page.overlay:
                self.page.overlay.append(self.options_card)
            if self.pill_card not in self.page.overlay:
                self.page.overlay.append(self.pill_card)
            if self.floating_btn not in self.page.overlay:
                self.page.overlay.append(self.floating_btn)
            self.is_mounted = True

        self.floating_btn.visible = True
        self.options_card.visible = False
        self.pill_card.visible = False
        self.inspection_layer.visible = False
        self._reposition_options()
        self._reposition_pill()
        try:
            self.page.update()
        except Exception:
            pass

    def hide(self):
        self.deactivate_mode()
        self.floating_btn.visible = False
        self.options_card.visible = False
        self.pill_card.visible = False
        try:
            self.page.update()
        except Exception:
            pass

    def destroy(self):
        self.hide()
        for ctrl in [self.inspection_layer, self.options_card, self.pill_card, self.floating_btn]:
            if ctrl in self.page.overlay:
                self.page.overlay.remove(ctrl)
        self.is_mounted = False
        try:
            self.page.update()
        except Exception:
            pass

    def close(self):
        self.service.stop()

    def on_language_changed(self):
        try:
            self.opt_clique_title.value = self.i18n.t("tab_clique", "Clique")
            self.opt_clique_desc.value = self.i18n.t("opt_clique_desc", "Usa o ponto exato da tela.")
            self.opt_selecao_title.value = self.i18n.t("tab_selecao", "Seleção")
            self.opt_selecao_desc.value = self.i18n.t("opt_selecao_desc", "Marca uma área da tela.")
            self.opt_deactivate_title.value = self.i18n.t("opt_deactivate_title", "Desativar")
            self.opt_deactivate_desc.value = self.i18n.t("opt_deactivate_desc", "Encerra o menu flutuante.")
            if self.page:
                self.page.update()
        except Exception:
            pass


class AndroidOverlayBridge:
    """
    Ponte de integração entre o IRIS em Python e o serviço nativo Android FloatingOverlayService.
    Comunica-se via socket local TCP (127.0.0.1:18274).
    Envia comandos e recebe eventos de toque/pixels e permissões, executando toda a classificação
    de cores no Python (ColorDatasetService e KDTree).
    """

    PORT = 18274

    def __init__(self, service):
        self.service = service
        self.dataset = service.dataset
        self.i18n = service.i18n
        self.port = self.PORT
        self.sock = None
        self.is_connected = False
        self.reader_thread = None
        self.running = False
        self._lock = threading.Lock()

        # Estados de permissões sincronizados com o servidor nativo Android
        self.overlay_granted = False
        self.media_projection_granted = False
        self._perm_event = threading.Event()
        self._overlay_req_event = threading.Event()
        self._capture_req_event = threading.Event()

    def connect(self, timeout: float = 1.2) -> bool:
        """Tenta conectar ao servidor nativo Android em localhost:18274."""
        with self._lock:
            if self.is_connected and self.sock:
                return True
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                s.settimeout(timeout)
                s.connect(("127.0.0.1", self.port))
                s.settimeout(None)
                self.sock = s
                self.is_connected = True
                self.running = True
            except Exception:
                self.is_connected = False
                self.sock = None
                return False

        if not self.reader_thread or not self.reader_thread.is_alive():
            self.reader_thread = threading.Thread(target=self._read_loop, daemon=True)
            self.reader_thread.start()
        return True

    def send(self, data: dict) -> bool:
        """Envia um comando JSON com quebra de linha ao serviço nativo."""
        with self._lock:
            if not self.is_connected or not self.sock:
                return False
            try:
                line = json.dumps(data, ensure_ascii=False) + "\n"
                self.sock.sendall(line.encode("utf-8"))
                return True
            except Exception as e:
                print(f"[AndroidOverlayBridge] Aviso envio socket: {e}")
                self.is_connected = False
                try:
                    self.sock.close()
                except Exception:
                    pass
                self.sock = None
                return False

    def _get_dataset_csv_path(self) -> str:
        try:
            p = self.service.dataset._resolve_csv_path()
            if p and os.path.exists(p):
                return os.path.abspath(p)
        except Exception:
            pass
        return ""

    def check_permissions(self, timeout: float = 1.5) -> dict:
        """Consulta o servidor nativo sobre o estado real de SYSTEM_ALERT_WINDOW e MediaProjection."""
        if not self.is_connected and not self.connect(timeout=1.0):
            return {"available": False, "overlay": False, "media_projection": False}
        self._perm_event.clear()
        payload = {"cmd": "check_permissions"}
        csv_path = self._get_dataset_csv_path()
        if csv_path:
            payload["csv_path"] = csv_path
        if not self.send(payload):
            return {"available": False, "overlay": False, "media_projection": False}
        self._perm_event.wait(timeout=timeout)
        return {
            "available": True,
            "overlay": bool(self.overlay_granted),
            "media_projection": bool(self.media_projection_granted),
        }

    def request_overlay_permission(self, timeout: float = 60.0) -> bool:
        """Solicita abertura da tela Settings.ACTION_MANAGE_OVERLAY_PERMISSION e aguarda retorno ao app."""
        if not self.is_connected and not self.connect(timeout=1.0):
            return False
        self._overlay_req_event.clear()
        if not self.send({"cmd": "request_overlay_permission"}):
            return False
        self._overlay_req_event.wait(timeout=timeout)
        return bool(self.overlay_granted)

    def request_screen_capture(self, timeout: float = 45.0) -> bool:
        """Solicita consentimento oficial do MediaProjectionManager e aguarda resposta do usuário."""
        if not self.is_connected and not self.connect(timeout=1.0):
            return False
        self._capture_req_event.clear()
        if not self.send({"cmd": "request_screen_capture"}):
            return False
        self._capture_req_event.wait(timeout=timeout)
        return bool(self.media_projection_granted)

    def start_overlay(self) -> bool:
        """Solicita a inicialização do overlay nativo sobre outros aplicativos."""
        if not self.is_connected:
            if not self.connect():
                return False
        payload = {"cmd": "start"}
        csv_path = self._get_dataset_csv_path()
        if csv_path:
            payload["csv_path"] = csv_path
        return self.send(payload)

    def stop_overlay(self):
        """Oculta o overlay nativo e desativa o serviço de primeiro plano e MediaProjection."""
        self.media_projection_granted = False
        if self.is_connected:
            self.send({"cmd": "stop"})

    def shutdown(self):
        """Encerra a conexão e libera os recursos da ponte."""
        self.running = False
        if self.is_connected:
            try:
                self.send({"cmd": "stop"})
                if self.sock:
                    self.sock.close()
            except Exception:
                pass
            self.sock = None
            self.is_connected = False

    def _read_loop(self):
        """Thread em segundo plano que recebe eventos do Android e reconecta automaticamente se necessário."""
        buf = ""
        while self.running:
            if not self.is_connected or not self.sock:
                if not self.running:
                    break
                time.sleep(0.5)
                try:
                    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                    s.settimeout(1.2)
                    s.connect(("127.0.0.1", self.port))
                    s.settimeout(None)
                    with self._lock:
                        self.sock = s
                        self.is_connected = True
                    buf = ""
                except Exception:
                    continue

            try:
                chunk = self.sock.recv(4096)
                if not chunk:
                    with self._lock:
                        self.is_connected = False
                        try:
                            if self.sock:
                                self.sock.close()
                        except Exception:
                            pass
                        self.sock = None
                    continue
                buf += chunk.decode("utf-8", errors="replace")
                while "\n" in buf:
                    line, buf = buf.split("\n", 1)
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        msg = json.loads(line)
                        self._handle_event(msg)
                    except Exception as ex:
                        print(f"[AndroidOverlayBridge] Erro processando evento JSON: {ex}")
            except Exception:
                with self._lock:
                    self.is_connected = False
                    try:
                        if self.sock:
                            self.sock.close()
                    except Exception:
                        pass
                    self.sock = None
                if not self.running:
                    break
                time.sleep(0.5)

    def _handle_event(self, event: dict):
        evt_type = event.get("event")

        # 0. Eventos de status e retorno de permissões nativas Android
        if evt_type == "permissions_status":
            self.overlay_granted = bool(event.get("overlay", False))
            self.media_projection_granted = bool(event.get("media_projection", False))
            self._perm_event.set()
            return

        if evt_type == "overlay_permission_result":
            self.overlay_granted = bool(event.get("granted", False))
            self._overlay_req_event.set()
            self._perm_event.set()
            return

        if evt_type == "media_projection_result":
            self.media_projection_granted = bool(event.get("granted", False))
            if self.media_projection_granted:
                self.service.is_running = True
                if self.service.on_status_change:
                    try:
                        self.service.on_status_change(True)
                    except Exception:
                        pass
            self._capture_req_event.set()
            self._perm_event.set()
            if not self.media_projection_granted:
                self.service._notify_permission_message(
                    self.i18n.t(
                        "perm_screen_capture_denied",
                        "A captura da tela não foi autorizada. Não é possível identificar cores de outros aplicativos sem essa permissão.",
                    )
                )
            return

        # 1. Pixel capturado na tela física por MediaProjection (Modo Clique)
        if evt_type == "pixel_sampled":
            r = int(event.get("r", 0))
            g = int(event.get("g", 0))
            b = int(event.get("b", 0))

            res = self.service.classify_screen_pixel(r, g, b)
            family_translated = self.i18n.translate_color(res["family"])

            # Responde ao serviço nativo com os dados classificados
            self.send({
                "cmd": "result_single",
                "hex": res["hex"],
                "name": family_translated,
                "family": res["family"],
                "specific_name": res["specific_name"],
                "detail": res["tone_detail"],
            })

        # 2. Amostra de pixels capturados na área selecionada (Modo Seleção)
        elif evt_type == "area_sampled":
            raw_pixels = event.get("pixels", [])
            if not raw_pixels:
                return
            try:
                pixels_rgb = np.array(raw_pixels, dtype=np.int32)
                top_colors = self.service.classify_screen_area(pixels_rgb, max_colors=5)

                # Envia para a janela flutuante no Android renderizar o card de área
                self.send({
                    "cmd": "result_area",
                    "colors": top_colors,
                })
            except Exception as e:
                print(f"[AndroidOverlayBridge] Erro analisando área: {e}")

        # 3. Notificação de mudança de modo vinda da UI flutuante nativa
        elif evt_type == "mode_changed":
            new_mode = event.get("mode")
            self.service.mode = None if new_mode == "idle" else new_mode

        # 4. Botão de encerramento acionado no Android
        elif evt_type == "stop_requested":
            self.service.stop()

        elif evt_type == "capture_denied":
            self.media_projection_granted = False
            self._capture_req_event.set()
            print("[AndroidOverlayBridge] Captura de tela cancelada pelo usuário no Android.")
            self.service._notify_permission_message(
                self.i18n.t(
                    "perm_screen_capture_denied",
                    "A captura da tela não foi autorizada. Não é possível identificar cores de outros aplicativos sem essa permissão.",
                )
            )


class ScreenFloatingService:
    """
    Serviço do Menu Flutuante Suspenso (Tela) para identificação de cores do desktop e celular.
    Suporta modo Desktop (janelas nativas Tkinter) e modo Mobile (overlay nativo Android sobre outros apps).
    """

    _instance = None
    is_available = True

    @classmethod
    def get_instance(cls):
        if cls._instance is None:
            cls._instance = ScreenFloatingService()
        return cls._instance

    def __init__(self, page=None, dataset=None):
        self.is_available = True
        self.is_running = False
        self.mode = None
        self.is_menu_open = False
        self.dock_side = "right"
        self.on_status_change = None
        self.page = page
        self.mobile_overlay = None
        self.android_bridge = None

        self.dataset = dataset or ColorDatasetService()
        if not self.dataset.is_loaded:
            threading.Thread(target=self.dataset.load, daemon=True).start()

        self.i18n = I18nService.get_instance()
        self.i18n.add_listener(self._on_language_changed)

        self.current_hex = "#94A3B8"
        self.current_name = self.i18n.t("waiting_click")
        self.current_detail = self.i18n.t("waiting_click_desc")
        self.area_colors = []

        # Desktop Tkinter state
        self.tk_thread = None
        self._thread_initialized = threading.Event()
        self.root = None
        self.btn_win = None
        self.options_win = None
        self.pill_win = None
        self.reticle_win = None
        self.overlay_win = None
        self.overlay_canvas = None
        self._eye_photo = None
        self._reticle_hide_timer = None

        self.btn_size = 56
        self.opt_w = 280
        self.opt_h = 250
        self.pill_w = 248
        self.pill_h = 60
        self.ret_size = 32

        self.btn_x = 0
        self.btn_y = 0
        self.drag_start_x = 0
        self.drag_start_y = 0
        self.is_dragging_btn = False
        self.mouse_listener = None
        self.sel_start_x = None
        self.sel_start_y = None
        self.sel_cur_x = 0
        self.sel_cur_y = 0
        self.is_drawing_area = False
        self.area_rect_id = None

    # =========================================================================
    # MÉTODOS DE CLASSIFICAÇÃO DE CORES DA TELA (COMPARTILHADOS E TESTÁVEIS)
    # =========================================================================
    def classify_screen_pixel(self, r: int, g: int, b: int) -> dict:
        """Classifica um único pixel RGB da tela e atualiza o estado atual do serviço."""
        family, tone_detail, hex_code = self.dataset.classify_color(r, g, b)
        specific_name = self.dataset.get_closest_color_name(r, g, b)

        self.current_hex = hex_code
        self.current_name = family
        self.current_detail = tone_detail

        return {
            "family": family,
            "name": self.i18n.translate_color(family),
            "tone_detail": tone_detail,
            "detail": tone_detail,
            "hex": hex_code,
            "specific_name": specific_name,
            "r": int(max(0, min(255, int(round(float(r)))))),
            "g": int(max(0, min(255, int(round(float(g)))))),
            "b": int(max(0, min(255, int(round(float(b)))))),
        }

    def classify_screen_area(self, pixels_rgb, max_colors: int = 5) -> list[dict]:
        """Classifica uma matriz de pixels RGB da tela em cores predominantes e porcentagens."""
        if pixels_rgb is None:
            return []
        arr = np.asarray(pixels_rgb, dtype=np.int32)
        if arr.ndim == 3 and arr.shape[2] >= 3:
            arr = arr[:, :, :3].reshape(-1, 3)
        elif arr.ndim != 2 or arr.shape[1] < 3:
            return []
        else:
            arr = arr[:, :3]

        if len(arr) == 0:
            return []

        if len(arr) > 2500:
            idx = np.linspace(0, len(arr) - 1, 2500, dtype=int)
            arr = arr[idx]

        distances, indices = self.dataset.query(arr)
        top_colors = []

        if indices is not None and self.dataset.names is not None:
            labels = self.dataset.names[indices]
            counter = Counter(labels)
            total = len(labels)
            if total == 0:
                return []

            for label, count in counter.most_common(max_colors):
                pct = (count / total) * 100.0
                if pct < 3.0 and len(top_colors) >= 1:
                    continue
                sel = labels == label
                mean_rgb = arr[sel].mean(axis=0).astype(int)
                mr, mg, mb = int(mean_rgb[0]), int(mean_rgb[1]), int(mean_rgb[2])

                family, tone_detail, hex_code = self.dataset.classify_color(mr, mg, mb)
                label_str = str(label)
                top_colors.append({
                    "name": self.i18n.translate_color(family),
                    "family": family,
                    "specific_name": label_str,
                    "detail": f"{pct:.0f}% · {label_str} · {hex_code}",
                    "tone_detail": tone_detail,
                    "hex": hex_code,
                    "pct": pct,
                })
        else:
            # Fallback caso o dataset não esteja carregado
            unknown_label = self.i18n.t("color_unknown", "Desconhecido")
            family_groups = {}
            total = len(arr)
            for idx_p in range(total):
                pr, pg, pb = int(arr[idx_p, 0]), int(arr[idx_p, 1]), int(arr[idx_p, 2])
                fam, _, _ = self.dataset.classify_color(pr, pg, pb)
                family_groups.setdefault(fam, []).append((pr, pg, pb))

            sorted_groups = sorted(family_groups.items(), key=lambda kv: len(kv[1]), reverse=True)[:max_colors]
            for fam, rgb_list in sorted_groups:
                pct = (len(rgb_list) / total) * 100.0
                if pct < 3.0 and len(top_colors) >= 1:
                    continue
                arr_rgb = np.array(rgb_list, dtype=np.float64)
                mr, mg, mb = int(arr_rgb[:, 0].mean()), int(arr_rgb[:, 1].mean()), int(arr_rgb[:, 2].mean())
                family, tone_detail, hex_code = self.dataset.classify_color(mr, mg, mb)
                top_colors.append({
                    "name": self.i18n.translate_color(family),
                    "family": family,
                    "specific_name": unknown_label,
                    "detail": f"{pct:.0f}% · {unknown_label} · {hex_code}",
                    "tone_detail": tone_detail,
                    "hex": hex_code,
                    "pct": pct,
                })

        self.area_colors = top_colors
        if top_colors:
            self.current_hex = top_colors[0]["hex"]
            self.current_name = top_colors[0]["family"]
            self.current_detail = f"{top_colors[0]['specific_name']} · {top_colors[0]['hex']}"

        return top_colors

    def sample_point(self, norm_x: float, norm_y: float, screen_rgb: np.ndarray = None) -> dict | None:
        """
        Amostra um ponto normalizado [0.0, 1.0] de um buffer de tela RGB (ou da tela física).
        """
        try:
            nx = max(0.0, min(1.0, float(norm_x)))
            ny = max(0.0, min(1.0, float(norm_y)))
        except (ValueError, TypeError):
            return None
        if np.isnan(nx) or np.isnan(ny):
            return None

        if screen_rgb is not None and isinstance(screen_rgb, np.ndarray) and screen_rgb.size > 0:
            h, w = screen_rgb.shape[:2]
            px = max(0, min(int(nx * w), w - 1))
            py = max(0, min(int(ny * h), h - 1))
            pixel = screen_rgb[py, px]
            r, g, b = int(pixel[0]), int(pixel[1]), int(pixel[2])
            return self.classify_screen_pixel(r, g, b)

        sw = getattr(self, "sw", 1920) or 1920
        sh = getattr(self, "sh", 1080) or 1080
        res = self._grab_screen_pixel(int(nx * sw), int(ny * sh))
        if res is None:
            return None
        return self.classify_screen_pixel(res[0], res[1], res[2])

    def sample_area(
        self,
        norm_x0: float,
        norm_y0: float,
        norm_x1: float,
        norm_y1: float,
        screen_rgb: np.ndarray = None,
    ) -> list[dict]:
        """
        Amostra uma região retangular normalizada [0.0, 1.0] de um buffer de tela RGB.
        """
        try:
            nx0 = max(0.0, min(1.0, float(norm_x0)))
            ny0 = max(0.0, min(1.0, float(norm_y0)))
            nx1 = max(0.0, min(1.0, float(norm_x1)))
            ny1 = max(0.0, min(1.0, float(norm_y1)))
        except (ValueError, TypeError):
            return []
        if any(np.isnan(v) for v in (nx0, ny0, nx1, ny1)):
            return []

        if screen_rgb is not None and isinstance(screen_rgb, np.ndarray) and screen_rgb.size > 0:
            h, w = screen_rgb.shape[:2]
            x0 = max(0, min(int(min(nx0, nx1) * w), w - 1))
            x1 = max(0, min(int(round(max(nx0, nx1) * w)), w))
            y0 = max(0, min(int(min(ny0, ny1) * h), h - 1))
            y1 = max(0, min(int(round(max(ny0, ny1) * h)), h))
            if (x1 - x0) < 3 or (y1 - y0) < 3:
                return []
            region = screen_rgb[y0:y1, x0:x1]
            return self.classify_screen_area(region)

        return []

    def _notify_permission_message(self, message: str):
        """Exibe um aviso amigável na interface Flet caso uma permissão seja negada ou cancelada."""
        if not self.page or not message:
            return
        try:
            snack = ft.SnackBar(
                content=ft.Text(message, color="#FFFFFF", size=13),
                bgcolor="#1E293B",
                duration=4000,
            )
            self.page.overlay.append(snack)
            snack.open = True
            self.page.update()
        except Exception as e:
            print(f"[ScreenFloatingService] Aviso ao exibir mensagem: {e}")

    def _prompt_dialog_async(self, title: str, description: str, confirm_text: str) -> asyncio.Future:
        """Exibe um diálogo explicativo antes de abrir configurações/permissões do Android."""
        loop = asyncio.get_running_loop()
        fut = loop.create_future()

        if not self.page:
            fut.set_result(True)
            return fut

        def _close(confirmed: bool):
            try:
                dlg.open = False
                self.page.update()
            except Exception:
                pass
            if not fut.done():
                fut.set_result(confirmed)

        dlg = ft.AlertDialog(
            modal=True,
            title=ft.Text(title, size=17, weight=ft.FontWeight.W_700, color="#0F1923"),
            content=ft.Text(description, size=13.5, color="#475569"),
            actions=[
                ft.TextButton(
                    self.i18n.t("perm_btn_cancel", "Cancelar"),
                    on_click=lambda _: _close(False),
                ),
                ft.FilledButton(
                    confirm_text,
                    bgcolor="#1D5CD4",
                    color="#FFFFFF",
                    on_click=lambda _: _close(True),
                ),
            ],
            actions_alignment=ft.MainAxisAlignment.END,
        )

        try:
            self.page.overlay.append(dlg)
            dlg.open = True
            self.page.update()
        except Exception:
            if not fut.done():
                fut.set_result(True)

        return fut

    def start(self, on_status_change=None, page=None):
        """Ativa o menu flutuante suspenso verificando as permissões necessárias."""
        self.on_status_change = on_status_change
        if page:
            self.page = page

        if self.current_name in ("Aguardando clique", "Waiting for click", ""):
            self.current_name = self.i18n.t("waiting_click")
            self.current_detail = self.i18n.t("waiting_click_desc")

        # 1. Modo Desktop Nativo (Janelas flutuantes Tkinter fora do app, sobre qualquer janela/programa)
        if DESKTOP_SCREEN_AVAILABLE:
            if self.root is None:
                self.is_running = True
                self.tk_thread = threading.Thread(target=self._run_tk_thread, daemon=True)
                self.tk_thread.start()
                self._thread_initialized.wait(timeout=2.0)
            else:
                self.is_running = True
                self.root.after(0, self._show_floating_button)

            if self.on_status_change:
                try:
                    self.on_status_change(True)
                except Exception:
                    pass
            return

        # 2. Modo Mobile Android: Verifica permissões nativas (SYSTEM_ALERT_WINDOW e MediaProjection)
        # antes de considerar o overlay ativo.
        if not self.android_bridge:
            self.android_bridge = AndroidOverlayBridge(self)

        if self.page and hasattr(self.page, "run_task"):
            self.page.run_task(self._start_mobile_async)
        else:
            threading.Thread(target=self._start_mobile_sync, daemon=True).start()

    async def _start_mobile_async(self):
        """Fluxo assíncrono completo de verificação e solicitação de permissões no Android (Objetivos 3.3 e 3.4)."""
        perms = await asyncio.to_thread(self.android_bridge.check_permissions, 1.5)

        if perms.get("available"):
            # Passo 1: Verificar permissão de sobreposição (SYSTEM_ALERT_WINDOW / Settings.canDrawOverlays)
            overlay_ok = perms.get("overlay", False)
            if not overlay_ok:
                proceed = await self._prompt_dialog_async(
                    self.i18n.t("perm_overlay_title", "Permissão de sobreposição"),
                    self.i18n.t(
                        "perm_overlay_desc",
                        "Para exibir o botão flutuante do IRIS sobre outros aplicativos, autorize 'Sobrepor a outros apps' nas configurações do Android.",
                    ),
                    self.i18n.t("perm_btn_open_settings", "Abrir configurações"),
                )
                if not proceed:
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    self._notify_permission_message(
                        self.i18n.t(
                            "perm_overlay_denied",
                            "A permissão de sobreposição não foi concedida. O menu flutuante externo não pôde ser ativado.",
                        )
                    )
                    return

                # Direciona para a tela de configurações e aguarda o retorno ao IRIS
                overlay_ok = await asyncio.to_thread(self.android_bridge.request_overlay_permission, 90.0)
                if not overlay_ok:
                    # Verifica novamente com Settings.canDrawOverlays()
                    recheck = await asyncio.to_thread(self.android_bridge.check_permissions, 1.5)
                    overlay_ok = recheck.get("overlay", False)

                if not overlay_ok:
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    self._notify_permission_message(
                        self.i18n.t(
                            "perm_overlay_denied",
                            "A permissão de sobreposição não foi concedida. O menu flutuante externo não pôde ser ativado.",
                        )
                    )
                    return

            # Passo 2: Verificar consentimento de captura de tela (MediaProjection)
            capture_ok = perms.get("media_projection", False)
            if not capture_ok:
                proceed_cap = await self._prompt_dialog_async(
                    self.i18n.t("perm_screen_capture_title", "Captura de tela para leitura de cores"),
                    self.i18n.t(
                        "perm_screen_capture_desc",
                        "O IRIS solicitará permissão do Android para capturar pixels da tela exclusivamente para identificar cores nos modos Clique e Seleção.",
                    ),
                    self.i18n.t("perm_btn_continue", "Continuar"),
                )
                if not proceed_cap:
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    self._notify_permission_message(
                        self.i18n.t(
                            "perm_screen_capture_denied",
                            "A captura da tela não foi autorizada. Não é possível identificar cores de outros aplicativos sem essa permissão.",
                        )
                    )
                    return

                capture_ok = await asyncio.to_thread(self.android_bridge.request_screen_capture, 45.0)
                if not capture_ok:
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    return

            # Ambas as permissões confirmadas: inicia o serviço nativo Android
            self.is_running = True
            started_native = await asyncio.to_thread(self.android_bridge.start_overlay)
            if started_native:
                if self.on_status_change:
                    try:
                        self.on_status_change(True)
                    except Exception:
                        pass
                return

        # Fallback caso o servidor nativo não esteja disponível (ex: preview de desenvolvimento sem APK)
        try:
            import flet_permission_handler as fph
            perm = fph.PermissionHandler()
            if self.page and hasattr(self.page, "services") and perm not in self.page.services:
                self.page.services.append(perm)
            status = await perm.get_status(fph.Permission.SYSTEM_ALERT_WINDOW)
            if status != fph.PermissionStatus.GRANTED:
                req_res = await perm.request(fph.Permission.SYSTEM_ALERT_WINDOW)
                if req_res != fph.PermissionStatus.GRANTED:
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    self._notify_permission_message(
                        self.i18n.t(
                            "perm_overlay_denied",
                            "A permissão de sobreposição não foi concedida. O menu flutuante externo não pôde ser ativado.",
                        )
                    )
                    return
        except Exception:
            pass

        self.is_running = True
        if not self.mobile_overlay and self.page:
            self.mobile_overlay = MobileFloatingOverlay(self.page, self)
        if self.mobile_overlay:
            self.mobile_overlay.show()
        if self.on_status_change:
            try:
                self.on_status_change(True)
            except Exception:
                pass

    def _start_mobile_sync(self):
        """Fallback síncrono quando não há loop Flet ativo."""
        perms = self.android_bridge.check_permissions(1.5)
        if perms.get("available"):
            if not perms.get("overlay", False):
                if not self.android_bridge.request_overlay_permission(60.0):
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    return
            if not perms.get("media_projection", False):
                if not self.android_bridge.request_screen_capture(45.0):
                    self.is_running = False
                    if self.on_status_change:
                        self.on_status_change(False)
                    return
            self.is_running = True
            if self.android_bridge.start_overlay():
                if self.on_status_change:
                    self.on_status_change(True)
                return

    def stop(self):
        """Desativa o menu flutuante, libera a sessão de captura e oculta as janelas."""
        self.is_running = False
        self.mode = None
        self.is_menu_open = False
        self.area_colors = []

        if self.android_bridge:
            try:
                self.android_bridge.stop_overlay()
            except Exception:
                pass

        if self.mobile_overlay:
            try:
                self.mobile_overlay.hide()
            except Exception:
                pass

        if self.mouse_listener and self.mouse_listener.is_alive():
            try:
                self.mouse_listener.stop()
            except Exception:
                pass
            self.mouse_listener = None

        if self.root:
            try:
                self.root.after(0, self._hide_all_windows)
            except Exception:
                pass

        if self.on_status_change:
            try:
                self.on_status_change(False)
            except Exception:
                pass

    def shutdown(self):
        """Encerramento completo ao fechar o app Flet."""
        self.stop()
        if self.android_bridge:
            try:
                self.android_bridge.shutdown()
            except Exception:
                pass
            self.android_bridge = None
        if self.mobile_overlay:
            try:
                self.mobile_overlay.destroy()
            except Exception:
                pass
            self.mobile_overlay = None
        if self.root:
            try:
                self.root.after(0, self.root.quit)
            except Exception:
                pass

    def _show_floating_button(self):
        """Exibe o botão flutuante e restaura seu estado na thread do Tkinter."""
        self.mode = None
        self.is_menu_open = False
        self.area_colors = []

        if self.dock_side == "right":
            self.btn_x = self.sw - self.btn_size - 14
        else:
            self.btn_x = 14

        self._update_btn_geometry()
        if self.btn_win:
            self.btn_win.attributes("-alpha", 0.75)
            self.btn_win.deiconify()
            self.btn_win.lift()

    def _on_language_changed(self, lang):
        """Atualiza os textos das janelas do menu flutuante ao mudar de idioma."""
        if self.current_name in ("Aguardando clique", "Waiting for click", ""):
            self.current_name = self.i18n.t("waiting_click")
            self.current_detail = self.i18n.t("waiting_click_desc")
        elif self.mode == "selecao" and not self.area_colors:
            self.current_name = self.i18n.t("waiting_select")
            self.current_detail = self.i18n.t("waiting_select_desc")
        else:
            self.current_name = self.i18n.translate_color(self.current_name)

        if self.mobile_overlay:
            try:
                self.mobile_overlay.on_language_changed()
            except Exception:
                pass

        if self.root:
            def _update_ui():
                try:
                    if self.options_win and self.options_win.winfo_exists():
                        self._render_options_card()
                    if self.pill_win and self.pill_win.winfo_exists():
                        self._render_pill_card()
                except Exception as ex:
                    print(f"Erro ao atualizar UI do menu flutuante: {ex}")

            try:
                self.root.after(0, _update_ui)
            except Exception:
                pass

    def _hide_all_windows(self):
        """Oculta todas as janelas na thread do Tkinter."""
        if self.btn_win:
            self.btn_win.withdraw()
        if self.options_win:
            self.options_win.withdraw()
        if self.pill_win:
            self.pill_win.withdraw()
        if self.reticle_win:
            self.reticle_win.withdraw()
        if self.overlay_win:
            if self.overlay_canvas:
                self.overlay_canvas.delete("all")
            self.overlay_win.withdraw()

    def _run_tk_thread(self):
        """Loop principal do Tkinter persistente."""
        self.root = tk.Tk()
        self.root.withdraw()

        self.sw = self.root.winfo_screenwidth()
        self.sh = self.root.winfo_screenheight()

        self.btn_x = self.sw - self.btn_size - 14
        self.btn_y = int(self.sh * 0.38)
        self.dock_side = "right"

        self._build_button_window()
        self._build_options_window()
        self._build_pill_window()
        self._build_reticle_window()
        self._build_overlay_window()

        self._thread_initialized.set()

        self.root.mainloop()

        try:
            self.root.destroy()
        except Exception:
            pass
        self.root = None

    def _build_button_window(self):
        self.btn_win = tk.Toplevel(self.root)
        self.btn_win.overrideredirect(True)
        self.btn_win.attributes("-topmost", True)
        self.btn_win.attributes("-alpha", 0.75)

        trans_key = "#010203"
        self.btn_win.config(bg=trans_key)
        self.btn_win.wm_attributes("-transparentcolor", trans_key)

        canvas = tk.Canvas(
            self.btn_win,
            width=self.btn_size,
            height=self.btn_size,
            bg=trans_key,
            highlightthickness=0,
            cursor="hand2",
        )
        canvas.pack(fill=tk.BOTH, expand=True)

        try:
            im = Image.open("assets/floating_eye.png").convert("RGBA")
            arr = np.array(im)
            alpha = arr[:, :, 3]
            mask = alpha >= 60
            rows = np.where(mask.any(axis=1))[0]
            cols = np.where(mask.any(axis=0))[0]
            if len(rows) and len(cols):
                arr[alpha < 60] = 0
                cleaned = Image.fromarray(arr).crop((cols[0], rows[0], cols[-1] + 1, rows[-1] + 1))
            else:
                cleaned = im

            resized = cleaned.resize((self.btn_size, self.btn_size), Image.Resampling.LANCZOS)
            arr_res = np.array(resized)
            a = arr_res[:, :, 3]
            arr_res[a < 90] = [1, 2, 3, 0]
            arr_res[a >= 90, 3] = 255
            final_img = Image.fromarray(arr_res)

            self._eye_photo = ImageTk.PhotoImage(final_img)
            canvas.create_image(self.btn_size // 2, self.btn_size // 2, image=self._eye_photo)
        except Exception:
            canvas.create_oval(3, 3, self.btn_size - 3, self.btn_size - 3, fill="#0D1B2A", outline="#FFFFFF", width=2)
            canvas.create_oval(18, 18, self.btn_size - 18, self.btn_size - 18, fill="#1D5CD4")

        canvas.bind("<ButtonPress-1>", self._on_btn_press)
        canvas.bind("<B1-Motion>", self._on_btn_drag)
        canvas.bind("<ButtonRelease-1>", self._on_btn_release)
        canvas.bind("<Enter>", self._on_btn_enter)
        canvas.bind("<Leave>", self._on_btn_leave)
        canvas.bind("<ButtonPress-3>", lambda e: self.stop())

        self._update_btn_geometry()

    def _update_btn_geometry(self):
        if not self.btn_win:
            return
        self.btn_win.geometry(f"{self.btn_size}x{self.btn_size}+{self.btn_x}+{self.btn_y}")

    def _on_btn_press(self, event):
        self.drag_start_x = event.x
        self.drag_start_y = event.y
        self.is_dragging_btn = False

    def _on_btn_drag(self, event):
        dx = event.x - self.drag_start_x
        dy = event.y - self.drag_start_y
        if abs(dx) > 3 or abs(dy) > 3:
            self.is_dragging_btn = True

        self.btn_x += dx
        self.btn_y += dy

        self.btn_x = max(10, min(self.btn_x, self.sw - self.btn_size - 10))
        self.btn_y = max(10, min(self.btn_y, self.sh - self.btn_size - 10))

        self.btn_win.attributes("-alpha", 1.0)
        self._update_btn_geometry()

        if self.is_menu_open:
            self._reposition_options()
        if self.mode:
            self._reposition_pill()

    def _on_btn_release(self, event):
        if not self.is_dragging_btn:
            self.toggle_options()
        else:
            if self.btn_x > self.sw // 2:
                self.dock_side = "right"
            else:
                self.dock_side = "left"

            self.btn_x = max(10, min(self.btn_x, self.sw - self.btn_size - 10))
            self.btn_y = max(10, min(self.btn_y, self.sh - self.btn_size - 10))

            if not self.mode and not self.is_menu_open:
                self.btn_win.attributes("-alpha", 0.75)

            self._update_btn_geometry()
            if self.is_menu_open:
                self._reposition_options()
            if self.mode:
                self._reposition_pill()

    def _on_btn_enter(self, event):
        if self.btn_win:
            self.btn_win.attributes("-alpha", 1.0)

    def _on_btn_leave(self, event):
        if not self.mode and not self.is_menu_open and not self.is_dragging_btn:
            if self.btn_win:
                self.btn_win.attributes("-alpha", 0.75)

    def _build_options_window(self):
        self.options_win = tk.Toplevel(self.root)
        self.options_win.overrideredirect(True)
        self.options_win.attributes("-topmost", True)

        trans_key = "#010203"
        self.options_win.config(bg=trans_key)
        self.options_win.wm_attributes("-transparentcolor", trans_key)

        self.opt_canvas = tk.Canvas(
            self.options_win,
            width=self.opt_w,
            height=self.opt_h,
            bg=trans_key,
            highlightthickness=0,
        )
        self.opt_canvas.pack(fill=tk.BOTH, expand=True)

        self._render_options_card()
        self.options_win.withdraw()

    def _render_options_card(self):
        self.opt_canvas.delete("all")

        is_clique_active = self.mode == "clique"
        is_sel_active = self.mode == "selecao"

        self.opt_w = 280

        title1 = self.i18n.t("tab_clique") + (self.i18n.t("active_badge") if is_clique_active else "")
        desc1 = self.i18n.t("opt_clique_desc")
        title2 = self.i18n.t("tab_selecao") + (self.i18n.t("active_badge") if is_sel_active else "")
        desc2 = self.i18n.t("opt_selecao_desc")
        title3 = self.i18n.t("opt_deactivate_title", "Desativar")
        desc3 = self.i18n.t("opt_deactivate_desc", "Encerra o menu flutuante.")

        f_title = ("Segoe UI", 10, "bold")
        f_desc = ("Segoe UI", 8)
        text_w = self.opt_w - 76

        t1_temp = self.opt_canvas.create_text(62, 10, text=title1, font=f_title, anchor="nw")
        t1_box = self.opt_canvas.bbox(t1_temp)
        t1_h = (t1_box[3] - t1_box[1]) if t1_box else 18

        d1_temp = self.opt_canvas.create_text(62, 10 + t1_h + 3, text=desc1, font=f_desc, anchor="nw", width=text_w)
        d1_box = self.opt_canvas.bbox(d1_temp)
        d1_h = (d1_box[3] - d1_box[1]) if d1_box else 14

        t2_temp = self.opt_canvas.create_text(62, 10, text=title2, font=f_title, anchor="nw")
        t2_box = self.opt_canvas.bbox(t2_temp)
        t2_h = (t2_box[3] - t2_box[1]) if t2_box else 18

        d2_temp = self.opt_canvas.create_text(62, 10 + t2_h + 3, text=desc2, font=f_desc, anchor="nw", width=text_w)
        d2_box = self.opt_canvas.bbox(d2_temp)
        d2_h = (d2_box[3] - d2_box[1]) if d2_box else 14

        t3_temp = self.opt_canvas.create_text(62, 10, text=title3, font=f_title, anchor="nw")
        t3_box = self.opt_canvas.bbox(t3_temp)
        t3_h = (t3_box[3] - t3_box[1]) if t3_box else 18

        d3_temp = self.opt_canvas.create_text(62, 10 + t3_h + 3, text=desc3, font=f_desc, anchor="nw", width=text_w)
        d3_box = self.opt_canvas.bbox(d3_temp)
        d3_h = (d3_box[3] - d3_box[1]) if d3_box else 14

        self.opt_canvas.delete("all")

        card1_h = max(68, 12 + t1_h + 3 + d1_h + 14)
        card2_h = max(68, 12 + t2_h + 3 + d2_h + 14)
        card3_h = max(62, 10 + t3_h + 2 + d3_h + 12)

        y1 = 10
        y2 = y1 + card1_h + 8
        y3 = y2 + card2_h + 8
        self.opt_h = y3 + card3_h + 10

        self.opt_canvas.config(width=self.opt_w, height=self.opt_h)

        self._draw_rounded_rect(
            self.opt_canvas, 2, 2, self.opt_w - 2, self.opt_h - 2, radius=16, fill="#FFFFFF", outline="#E2E8F0", width=1.5
        )

        # Opção 1: Clique
        clique_bg = "#EEF4FE" if is_clique_active else "#F8FAFC"
        clique_border = "#1D5CD4" if is_clique_active else "#E2E8F0"
        self._draw_rounded_rect(
            self.opt_canvas, 10, y1, self.opt_w - 10, y1 + card1_h, radius=12, fill=clique_bg, outline=clique_border, width=1.5
        )
        icon1_y = y1 + (card1_h - 36) // 2
        self.opt_canvas.create_oval(18, icon1_y, 54, icon1_y + 36, fill="#FFFFFF", outline="#E2E8F0", width=1)
        self.opt_canvas.create_text(36, icon1_y + 18, text="✛", font=("Segoe UI", 13, "bold"), fill="#1D5CD4")
        self.opt_canvas.create_text(62, y1 + 12, text=title1, font=f_title, fill="#0F172A", anchor="nw")
        self.opt_canvas.create_text(62, y1 + 12 + t1_h + 2, text=desc1, font=f_desc, fill="#64748B", anchor="nw", width=text_w)

        # Opção 2: Seleção
        sel_bg = "#EEF4FE" if is_sel_active else "#F8FAFC"
        sel_border = "#1D5CD4" if is_sel_active else "#E2E8F0"
        self._draw_rounded_rect(
            self.opt_canvas, 10, y2, self.opt_w - 10, y2 + card2_h, radius=12, fill=sel_bg, outline=sel_border, width=1.5
        )
        icon2_y = y2 + (card2_h - 36) // 2
        self.opt_canvas.create_oval(18, icon2_y, 54, icon2_y + 36, fill="#FFFFFF", outline="#E2E8F0", width=1)
        self.opt_canvas.create_text(36, icon2_y + 18, text="⬚", font=("Segoe UI", 13, "bold"), fill="#1D5CD4")
        self.opt_canvas.create_text(62, y2 + 12, text=title2, font=f_title, fill="#0F172A", anchor="nw")
        self.opt_canvas.create_text(62, y2 + 12 + t2_h + 2, text=desc2, font=f_desc, fill="#64748B", anchor="nw", width=text_w)

        # Opção 3: Desativar
        self._draw_rounded_rect(
            self.opt_canvas, 10, y3, self.opt_w - 10, y3 + card3_h, radius=12, fill="#FEF2F2", outline="#FECACA", width=1.2
        )
        icon3_y = y3 + (card3_h - 36) // 2
        self.opt_canvas.create_oval(18, icon3_y, 54, icon3_y + 36, fill="#FFFFFF", outline="#FECACA", width=1)
        self.opt_canvas.create_text(36, icon3_y + 18, text="✕", font=("Segoe UI", 11, "bold"), fill="#DC2626")
        self.opt_canvas.create_text(62, y3 + 10, text=title3, font=f_title, fill="#DC2626", anchor="nw")
        self.opt_canvas.create_text(62, y3 + 10 + t3_h + 2, text=desc3, font=f_desc, fill="#64748B", anchor="nw", width=text_w)

        def on_options_click(event):
            x, y = event.x, event.y
            if 10 <= x <= self.opt_w - 10:
                if y1 <= y <= y1 + card1_h:
                    self.toggle_mode("clique")
                elif y2 <= y <= y2 + card2_h:
                    self.toggle_mode("selecao")
                elif y3 <= y <= y3 + card3_h:
                    self.stop()

        self.opt_canvas.bind("<ButtonPress-1>", on_options_click)

    def _reposition_options(self):
        if not self.options_win:
            return
        if self.dock_side == "right":
            ox = self.btn_x - self.opt_w - 10
        else:
            ox = self.btn_x + self.btn_size + 10

        oy = max(10, min(self.btn_y - (self.opt_h - self.btn_size) // 2, self.sh - self.opt_h - 20))
        self.options_win.geometry(f"{self.opt_w}x{self.opt_h}+{ox}+{oy}")

    def toggle_options(self):
        """Abre ou fecha o menu popup de opções."""
        self.is_menu_open = not self.is_menu_open
        if self.is_menu_open:
            self.btn_win.attributes("-alpha", 1.0)
            self._render_options_card()
            self._reposition_options()
            self.options_win.deiconify()
            self.options_win.lift()
        else:
            self.options_win.withdraw()
            if not self.mode:
                self._on_btn_leave(None)

    def toggle_mode(self, selected_mode: str):
        """Alterna ou desliga uma função."""
        if self.mode == selected_mode:
            self.deactivate_current_mode()
            self._render_options_card()
            return

        self.deactivate_current_mode()
        self.mode = selected_mode
        self.area_colors = []
        self._render_options_card()

        self.is_menu_open = False
        self.options_win.withdraw()

        self.show_pill()

        if self.mode == "clique":
            self.current_name = self.i18n.t("waiting_click")
            self.current_detail = self.i18n.t("waiting_click_desc")
            self._start_global_click_mode()
        elif self.mode == "selecao":
            self.current_name = self.i18n.t("waiting_select")
            self.current_detail = self.i18n.t("waiting_select_desc")
            self._start_selection_mode()

    def deactivate_current_mode(self):
        """Desliga o modo ativo e oculta as janelas de inspeção."""
        if self.mouse_listener and self.mouse_listener.is_alive():
            try:
                self.mouse_listener.stop()
            except Exception:
                pass
            self.mouse_listener = None

        if self.reticle_win:
            try:
                self.reticle_win.withdraw()
            except Exception:
                pass

        if self.overlay_win:
            try:
                if self.overlay_canvas:
                    self.overlay_canvas.delete("all")
                    self.area_rect_id = None
                self.overlay_win.withdraw()
            except Exception:
                pass

        self.is_drawing_area = False
        self.sel_start_x = None
        self.sel_start_y = None
        self.mode = None
        self.area_colors = []
        self.hide_pill()

        if self.btn_win and not self.is_menu_open:
            self.btn_win.attributes("-alpha", 0.75)

    def _build_pill_window(self):
        self.pill_win = tk.Toplevel(self.root)
        self.pill_win.overrideredirect(True)
        self.pill_win.attributes("-topmost", True)

        trans_key = "#010203"
        self.pill_win.config(bg=trans_key)
        self.pill_win.wm_attributes("-transparentcolor", trans_key)

        self.pill_canvas = tk.Canvas(
            self.pill_win,
            width=self.pill_w,
            height=self.pill_h,
            bg=trans_key,
            highlightthickness=0,
            cursor="hand2",
        )
        self.pill_canvas.pack(fill=tk.BOTH, expand=True)

        self.pill_win.withdraw()

    def _render_pill_card(self):
        self.pill_canvas.delete("all")

        if self.mode == "selecao" and self.area_colors:
            num_items = len(self.area_colors)
            self.pill_w = 272
            row_step = 68
            item_h = 60
            self.pill_h = 44 + num_items * row_step
            self.pill_canvas.config(width=self.pill_w, height=self.pill_h)

            self._draw_rounded_rect(
                self.pill_canvas, 2, 2, self.pill_w - 2, self.pill_h - 2, radius=16, fill="#FFFFFF", outline="#E2E8F0", width=1.5
            )

            self.pill_canvas.create_text(
                16, 20, text=self.i18n.t("area_colors_title").upper(),
                font=("Segoe UI", 8, "bold"), fill="#64748B", anchor="w"
            )

            for i, item in enumerate(self.area_colors):
                y = 36 + i * row_step

                self._draw_rounded_rect(
                    self.pill_canvas, 8, y, self.pill_w - 8, y + item_h, radius=12, fill="#F8FAFC", outline="#E2E8F0", width=1
                )

                swatch_y = y + (item_h - 36) // 2
                self._draw_rounded_rect(
                    self.pill_canvas, 16, swatch_y, 52, swatch_y + 36, radius=9, fill=item["hex"], outline="#CBD5E1", width=1
                )

                t_id = self.pill_canvas.create_text(
                    58, y + 8, text=item["name"],
                    font=("Segoe UI", 10, "bold"), fill="#0F172A", anchor="nw"
                )
                t_box = self.pill_canvas.bbox(t_id)
                sub_y = (t_box[3] + 2) if t_box else (y + 30)
                self.pill_canvas.create_text(
                    58, sub_y, text=f"{item['specific_name']} · {item['hex'].upper()}",
                    font=("Segoe UI", 7), fill="#64748B", anchor="nw", width=self.pill_w - 118
                )

                badge_w = 40
                badge_h = 24
                bx2 = self.pill_w - 14
                bx1 = bx2 - badge_w
                by1 = y + (item_h - badge_h) // 2
                self._draw_rounded_rect(
                    self.pill_canvas, bx1, by1, bx2, by1 + badge_h, radius=6, fill="#EEF4FE", outline="#D0E1FD", width=1
                )
                self.pill_canvas.create_text(
                    (bx1 + bx2) // 2, by1 + badge_h // 2, text=f"{item['pct']:.0f}%",
                    font=("Segoe UI", 8, "bold"), fill="#1D5CD4", anchor="center"
                )

        elif self.mode == "selecao" and not self.area_colors:
            title_text = self.i18n.t("select_area_hint")
            detail_text = self.i18n.t("drag_hint")

            f_title = ("Segoe UI", 10, "bold")
            f_detail = ("Segoe UI", 7)

            temp_t = self.pill_canvas.create_text(58, 22, text=title_text, font=f_title, anchor="nw")
            box_t = self.pill_canvas.bbox(temp_t)
            w_t = (box_t[2] - box_t[0]) if box_t else 120

            temp_d = self.pill_canvas.create_text(58, 42, text=detail_text, font=f_detail, anchor="nw")
            box_d = self.pill_canvas.bbox(temp_d)
            w_d = (box_d[2] - box_d[0]) if box_d else 120
            self.pill_canvas.delete("all")

            self.pill_w = max(240, min(360, 58 + max(w_t, w_d) + 24))
            self.pill_h = 80
            self.pill_canvas.config(width=self.pill_w, height=self.pill_h)

            self._draw_rounded_rect(
                self.pill_canvas, 2, 2, self.pill_w - 2, self.pill_h - 2, radius=20, fill="#FFFFFF", outline="#E2E8F0", width=1.5
            )

            self.pill_canvas.create_oval(14, 22, 50, 58, fill="#EEF4FE", outline="#D0E1FD", width=1)
            self.pill_canvas.create_text(
                32, 40, text="⬚", font=("Segoe UI", 13, "bold"), fill="#1D5CD4", anchor="center"
            )

            t_id = self.pill_canvas.create_text(
                58, 22, text=title_text,
                font=f_title, fill="#0F172A", anchor="nw"
            )
            t_box = self.pill_canvas.bbox(t_id)
            d_y = (t_box[3] + 4) if t_box else 42
            self.pill_canvas.create_text(
                58, d_y, text=detail_text,
                font=f_detail, fill="#64748B", anchor="nw", width=self.pill_w - 68
            )

        else:
            is_waiting = self.current_name in ("Aguardando clique", "Waiting for click", "")
            if is_waiting:
                title_text = self.i18n.t("waiting_click")
                detail_text = self.i18n.t("waiting_click_desc")
                swatch_fill = "#CBD5E1"
            else:
                title_text = self.i18n.translate_color(self.current_name)
                detail_text = self.current_detail
                swatch_fill = self.current_hex

            f_title = ("Segoe UI", 10, "bold")
            f_detail = ("Segoe UI", 7)

            temp_t = self.pill_canvas.create_text(58, 22, text=title_text, font=f_title, anchor="nw")
            box_t = self.pill_canvas.bbox(temp_t)
            w_t = (box_t[2] - box_t[0]) if box_t else 120

            temp_d = self.pill_canvas.create_text(58, 42, text=detail_text, font=f_detail, anchor="nw", width=280)
            box_d = self.pill_canvas.bbox(temp_d)
            w_d = (box_d[2] - box_d[0]) if box_d else 120
            h_d_bottom = box_d[3] if box_d else 54
            self.pill_canvas.delete("all")

            self.pill_w = max(240, min(360, 58 + max(w_t, w_d) + 36))
            self.pill_h = max(80, h_d_bottom + 16)
            self.pill_canvas.config(width=self.pill_w, height=self.pill_h)

            self._draw_rounded_rect(
                self.pill_canvas, 2, 2, self.pill_w - 2, self.pill_h - 2, radius=20, fill="#FFFFFF", outline="#E2E8F0", width=1.5
            )

            # Swatch de cor
            swatch_top = (self.pill_h - 38) // 2
            self._draw_rounded_rect(
                self.pill_canvas, 12, swatch_top, 50, swatch_top + 38, radius=9, fill=swatch_fill, outline="#CBD5E1", width=1
            )

            # Botão fechar (X)
            close_x = self.pill_w - 18
            close_y = 18
            self.pill_canvas.create_text(
                close_x, close_y, text="✕", font=("Segoe UI", 9, "bold"), fill="#94A3B8"
            )

            t_id = self.pill_canvas.create_text(
                58, 22, text=title_text,
                font=f_title, fill="#0F172A", anchor="nw"
            )
            t_box = self.pill_canvas.bbox(t_id)
            d_y = (t_box[3] + 4) if t_box else 42

            self.pill_canvas.create_text(
                58, d_y, text=detail_text,
                font=f_detail, fill="#64748B", anchor="nw", width=self.pill_w - 74
            )

            def on_pill_click(event):
                if event.x >= self.pill_w - 32 and event.y <= 32:
                    self.deactivate_current_mode()

            self.pill_canvas.bind("<ButtonPress-1>", on_pill_click)

        if self.pill_win and self.pill_win.state() != "withdrawn":
            self._reposition_pill()

    def _reposition_pill(self):
        if not self.pill_win:
            return
        if self.dock_side == "right":
            px = self.btn_x - self.pill_w - 10
        else:
            px = self.btn_x + self.btn_size + 10

        py = max(10, min(self.btn_y + (self.btn_size - self.pill_h) // 2, self.sh - self.pill_h - 20))
        self.pill_win.geometry(f"{self.pill_w}x{self.pill_h}+{px}+{py}")

    def show_pill(self):
        self._render_pill_card()
        self._reposition_pill()
        self.pill_win.deiconify()
        self.pill_win.lift()

    def hide_pill(self):
        if self.pill_win:
            self.pill_win.withdraw()

    def update_pill_color(self, hex_code: str, name: str, detail: str):
        """Atualiza os dados de cor única na barrinha flutuante."""
        self.current_hex = hex_code
        self.current_name = name
        self.current_detail = detail
        if self.pill_win and self.pill_win.state() != "withdrawn":
            self.show_pill()

    def update_area_colors(self, colors: list[dict]):
        """Atualiza a lista vertical de cores encontradas na área selecionada."""
        self.area_colors = colors
        if colors:
            self.current_hex = colors[0]["hex"]
            self.current_name = colors[0]["name"]
            self.current_detail = f"{colors[0]['specific_name']} · {colors[0]['hex']}"
        self.show_pill()

    def _build_reticle_window(self):
        self.reticle_win = tk.Toplevel(self.root)
        self.reticle_win.overrideredirect(True)
        self.reticle_win.attributes("-topmost", True)

        trans_key = "#010203"
        self.reticle_win.config(bg=trans_key)
        self.reticle_win.wm_attributes("-transparentcolor", trans_key)

        self.ret_canvas = tk.Canvas(
            self.reticle_win, width=self.ret_size, height=self.ret_size, bg=trans_key, highlightthickness=0
        )
        self.ret_canvas.pack(fill=tk.BOTH, expand=True)

        c = self.ret_size // 2
        r = 11
        self.ret_canvas.create_oval(c - r, c - r, c + r, c + r, outline="#FFFFFF", width=2)
        self.ret_canvas.create_oval(c - r + 1, c - r + 1, c + r - 1, c + r - 1, outline="#000000", width=1)
        self.ret_canvas.create_line(c, 1, c, c - r + 2, fill="#FFFFFF", width=1.5)
        self.ret_canvas.create_line(c, c + r - 2, c, self.ret_size - 1, fill="#FFFFFF", width=1.5)
        self.ret_canvas.create_line(1, c, c - r + 2, c, fill="#FFFFFF", width=1.5)
        self.ret_canvas.create_line(c + r - 2, c, self.ret_size - 1, c, fill="#FFFFFF", width=1.5)

        self.reticle_win.withdraw()
        self._reticle_hide_timer = None

        _make_window_click_through(self.reticle_win)

    def _show_reticle_at(self, screen_x: int, screen_y: int):
        if not self.reticle_win:
            return
        half = self.ret_size // 2
        self.reticle_win.geometry(f"{self.ret_size}x{self.ret_size}+{screen_x - half}+{screen_y - half}")
        self.reticle_win.deiconify()
        self.reticle_win.lift()

        if self._reticle_hide_timer:
            try:
                self.root.after_cancel(self._reticle_hide_timer)
            except Exception:
                pass
        self._reticle_hide_timer = self.root.after(2000, self._hide_reticle)

    def _hide_reticle(self):
        if self.reticle_win and self.reticle_win.state() != "withdrawn":
            self.reticle_win.withdraw()

    def _start_global_click_mode(self):
        """Inicia escuta global do mouse para o modo Clique com sincronia 1:1 e sem ocultar o cursor."""
        is_pressed = False
        last_update_time = [0.0]

        def on_click(x, y, button, pressed):
            nonlocal is_pressed
            if not self.is_running or self.mode != "clique":
                return False

            if button == mouse.Button.left:
                is_pressed = pressed
                if self._is_point_on_our_windows(x, y):
                    return

                if pressed:
                    if self.root:
                        self.root.after(0, self._hide_reticle)
                    self._sample_screen_pixel(int(x), int(y), is_final=False)
                else:
                    self._sample_screen_pixel(int(x), int(y), is_final=True)

        def on_move(x, y):
            nonlocal is_pressed
            if not self.is_running or self.mode != "clique" or not is_pressed:
                return

            now = time.time()
            if now - last_update_time[0] > 0.025:
                last_update_time[0] = now
                if not self._is_point_on_our_windows(x, y):
                    self._sample_screen_pixel(int(x), int(y), is_final=False)

        if self.mouse_listener and self.mouse_listener.is_alive():
            try:
                self.mouse_listener.stop()
            except Exception:
                pass

        self.mouse_listener = mouse.Listener(on_click=on_click, on_move=on_move)
        self.mouse_listener.start()

    def _is_point_on_our_windows(self, x, y):
        """Verifica se o ponto (x,y) está sobre as janelas do próprio IRIS."""
        if self.btn_win and self.btn_win.state() != "withdrawn":
            bx = self.btn_win.winfo_rootx()
            by = self.btn_win.winfo_rooty()
            if bx <= x <= bx + self.btn_size and by <= y <= by + self.btn_size:
                return True

        if self.options_win and self.options_win.state() != "withdrawn":
            ox = self.options_win.winfo_rootx()
            oy = self.options_win.winfo_rooty()
            if ox <= x <= ox + self.opt_w and oy <= y <= oy + self.opt_h:
                return True

        if self.pill_win and self.pill_win.state() != "withdrawn":
            px = self.pill_win.winfo_rootx()
            py = self.pill_win.winfo_rooty()
            if px <= x <= px + self.pill_w and py <= y <= py + self.pill_h:
                return True

        return False

    def _sample_screen_pixel(self, x: int, y: int, is_final: bool = False):
        """Captura o pixel da tela nas coordenadas físicas (x, y) e classifica a cor."""
        try:
            if self.reticle_win and self.reticle_win.state() != "withdrawn":
                self.reticle_win.withdraw()

            res = self._grab_screen_pixel(x, y)
            if res is None:
                return
            r, g, b = res
            classified = self.classify_screen_pixel(r, g, b)

            if self.root:
                self.root.after(
                    0,
                    self._apply_sampled_color,
                    classified["hex"],
                    classified["family"],
                    classified["tone_detail"],
                    x,
                    y,
                    is_final,
                )
        except Exception as e:
            print(f"Erro ao capturar pixel da tela: {e}")

    def _apply_sampled_color(self, hex_code: str, name: str, detail: str, x: int, y: int, is_final: bool = False):
        self.update_pill_color(hex_code, name, detail)
        if is_final:
            self._show_reticle_at(x, y)

    def _build_overlay_window(self):
        self.overlay_win = tk.Toplevel(self.root)
        self.overlay_win.overrideredirect(True)
        self.overlay_win.attributes("-topmost", True)
        self.overlay_win.geometry(f"{self.sw}x{self.sh}+0+0")

        trans_key = "#010203"
        self.overlay_win.config(bg=trans_key)
        self.overlay_win.wm_attributes("-transparentcolor", trans_key)

        self.overlay_canvas = tk.Canvas(
            self.overlay_win,
            width=self.sw,
            height=self.sh,
            bg=trans_key,
            highlightthickness=0,
        )
        self.overlay_canvas.pack(fill=tk.BOTH, expand=True)
        self.overlay_win.withdraw()

        _make_window_click_through(self.overlay_win)

    def _start_selection_mode(self):
        """Inicia o modo Seleção com escuta global via pynput e desenho em tempo real."""
        self.is_drawing_area = False
        self.sel_start_x = None
        self.sel_start_y = None

        if self.overlay_win:
            self.overlay_canvas.delete("all")
            self.area_rect_id = None
            self.overlay_win.deiconify()
            self.overlay_win.lift()

        self._sel_drawing_loop()

        def on_click(x, y, button, pressed):
            if not self.is_running or self.mode != "selecao":
                return False

            if button == mouse.Button.left:
                if self._is_point_on_our_windows(x, y):
                    return

                if pressed:
                    self.sel_start_x = int(x)
                    self.sel_start_y = int(y)
                    self.sel_cur_x = int(x)
                    self.sel_cur_y = int(y)
                    self.is_drawing_area = True
                else:
                    if not self.is_drawing_area or self.sel_start_x is None or self.sel_start_y is None:
                        return
                    self.is_drawing_area = False
                    end_x, end_y = int(x), int(y)
                    x1 = min(self.sel_start_x, end_x)
                    y1 = min(self.sel_start_y, end_y)
                    x2 = max(self.sel_start_x, end_x)
                    y2 = max(self.sel_start_y, end_y)
                    w, h = x2 - x1, y2 - y1
                    self.sel_start_x = None
                    self.sel_start_y = None

                    if self.root:
                        self.root.after(0, self._clear_selection_rect)
                        if w > 12 and h > 12:
                            self.root.after(25, self._sample_screen_area, x1, y1, w, h)

        def on_move(x, y):
            if not self.is_running or self.mode != "selecao":
                return
            if self.is_drawing_area:
                self.sel_cur_x = int(x)
                self.sel_cur_y = int(y)

        if self.mouse_listener and self.mouse_listener.is_alive():
            try:
                self.mouse_listener.stop()
            except Exception:
                pass

        self.mouse_listener = mouse.Listener(on_click=on_click, on_move=on_move)
        self.mouse_listener.start()

    def _clear_selection_rect(self):
        if self.overlay_canvas:
            self.overlay_canvas.delete("all")
            self.area_rect_id = None

    def _sel_drawing_loop(self):
        """Loop de 60 FPS para desenhar o retângulo de seleção em tempo real."""
        if not self.is_running or self.mode != "selecao":
            return

        if self.is_drawing_area and self.overlay_canvas and self.sel_start_x is not None and self.sel_cur_x is not None:
            if not self.area_rect_id:
                self.area_rect_id = self.overlay_canvas.create_rectangle(
                    self.sel_start_x, self.sel_start_y,
                    self.sel_cur_x, self.sel_cur_y,
                    outline="#1D5CD4", width=2, dash=(6, 3)
                )
            else:
                self.overlay_canvas.coords(
                    self.area_rect_id,
                    self.sel_start_x, self.sel_start_y,
                    self.sel_cur_x, self.sel_cur_y,
                )
        else:
            if self.area_rect_id and self.overlay_canvas:
                self.overlay_canvas.delete(self.area_rect_id)
                self.area_rect_id = None

        if self.root:
            self.root.after(16, self._sel_drawing_loop)

    def _sample_screen_area(self, x: int, y: int, w: int, h: int):
        """Captura região da tela e identifica a lista de cores predominantes."""
        try:
            if self.overlay_canvas:
                self.overlay_canvas.delete("all")
                self.area_rect_id = None
            if self.root:
                self.root.update_idletasks()

            pixels_rgb = None

            try:
                import mss
                with mss.mss() as sct:
                    region = {"top": y, "left": x, "width": w, "height": h}
                    shot = sct.grab(region)
                    arr = np.array(shot)
                    pixels_rgb = arr[:, :, [2, 1, 0]].reshape(-1, 3)
            except Exception:
                pass

            if pixels_rgb is None or len(pixels_rgb) == 0:
                try:
                    from PIL import ImageGrab
                    bbox = (x, y, x + w, y + h)
                    img = ImageGrab.grab(bbox=bbox)
                    pixels_rgb = np.array(img.convert("RGB")).reshape(-1, 3)
                except Exception:
                    pass

            if pixels_rgb is None or len(pixels_rgb) == 0:
                return

            top_colors = self.classify_screen_area(pixels_rgb, max_colors=5)
            if top_colors and self.root:
                self.root.after(0, self.update_area_colors, top_colors)
        except Exception as e:
            print(f"Erro na análise de área da tela: {e}")

    def _grab_screen_pixel(self, x: int, y: int) -> tuple[int, int, int] | None:
        """Captura cor RGB de um único pixel na tela de forma 1:1 (ordem R, G, B correta)."""
        # 1. Tenta MSS
        try:
            import mss
            with mss.mss() as sct:
                monitor = {"top": int(y), "left": int(x), "width": 1, "height": 1}
                s = sct.grab(monitor)
                r, g, b = s.pixel(0, 0)[:3]
                return int(r), int(g), int(b)
        except Exception:
            pass

        # 2. Tenta PIL ImageGrab com all_screens=True (suporta múltiplos monitores)
        try:
            from PIL import ImageGrab
            im = ImageGrab.grab(bbox=(int(x), int(y), int(x) + 1, int(y) + 1), all_screens=True)
            r, g, b = im.getpixel((0, 0))[:3]
            return int(r), int(g), int(b)
        except Exception:
            pass

        # 3. Tenta ctypes Windows GDI GetPixel com HDC do display
        try:
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.windll.user32
            gdi32 = ctypes.windll.gdi32
            user32.GetDC.restype = wintypes.HDC
            user32.GetDC.argtypes = [wintypes.HWND]
            user32.ReleaseDC.restype = ctypes.c_int
            user32.ReleaseDC.argtypes = [wintypes.HWND, wintypes.HDC]
            gdi32.GetPixel.restype = wintypes.COLORREF
            gdi32.GetPixel.argtypes = [wintypes.HDC, ctypes.c_int, ctypes.c_int]

            hdc = user32.GetDC(None)
            if hdc:
                pixel = gdi32.GetPixel(hdc, int(x), int(y))
                user32.ReleaseDC(None, hdc)
                if pixel != -1 and pixel != 0xFFFFFFFF:
                    r = pixel & 0xFF
                    g = (pixel >> 8) & 0xFF
                    b = (pixel >> 16) & 0xFF
                    return int(r), int(g), int(b)
        except Exception:
            pass

        # Retorna None caso a captura de tela física não tenha sido possível (NUNCA azul fixo!)
        return None

    def _draw_rounded_rect(self, canvas, x1, y1, x2, y2, radius=16, **kwargs):
        """Desenha um retângulo com cantos arredondados no Canvas do Tkinter."""
        points = [
            x1 + radius, y1,
            x2 - radius, y1,
            x2, y1,
            x2, y1 + radius,
            x2, y2 - radius,
            x2, y2,
            x2 - radius, y2,
            x1 + radius, y2,
            x1, y2,
            x1, y2 - radius,
            x1, y1 + radius,
            x1, y1,
        ]
        return canvas.create_polygon(points, smooth=True, **kwargs)
