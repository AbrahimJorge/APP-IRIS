import flet as ft
from theme import *


def SplashView(page: ft.Page | None = None) -> ft.View:
    """
    Tela inicial de carregamento (Splash Screen) do IRIS.
    Apresenta a identidade visual completa do projeto durante a preparação dos recursos.
    """
    top_phrase = ft.Container(
        padding=ft.Padding.only(top=36),
        alignment=ft.Alignment.CENTER,
        content=ft.Text(
            "MAIS CLAREZA, MAIS AUTONOMIA",
            size=11.5,
            weight=ft.FontWeight.W_700,
            color="#475569",
            text_align=ft.TextAlign.CENTER,
            style=ft.TextStyle(letter_spacing=0.9),
        ),
    )

    center_section = ft.Container(
        padding=ft.Padding.symmetric(horizontal=28),
        alignment=ft.Alignment.CENTER,
        content=ft.Column(
            spacing=0,
            horizontal_alignment=ft.CrossAxisAlignment.CENTER,
            alignment=ft.MainAxisAlignment.CENTER,
            tight=True,
            controls=[
                ft.Container(
                    width=148,
                    height=148,
                    border_radius=74,
                    bgcolor="#F0F4F9",
                    border=ft.Border.all(1.4, "#E2E8F0"),
                    alignment=ft.Alignment.CENTER,
                    content=ft.Container(
                        width=88,
                        height=88,
                        border_radius=24,
                        bgcolor="#E8F0FE",
                        alignment=ft.Alignment.CENTER,
                        content=ft.Image(
                            src="logo.png",
                            width=74,
                            height=74,
                            fit=ft.BoxFit.CONTAIN,
                        ),
                    ),
                ),
                ft.Container(height=24),
                ft.Text(
                    "IRIS",
                    size=34,
                    weight=ft.FontWeight.W_600,
                    color=COLOR_TEXT_PRIMARY,
                    text_align=ft.TextAlign.CENTER,
                ),
                ft.Container(height=8),
                ft.Text(
                    "Intelligent Recognition &\nIdentification System",
                    size=15,
                    weight=ft.FontWeight.W_400,
                    color=COLOR_TEXT_MUTED,
                    text_align=ft.TextAlign.CENTER,
                    style=ft.TextStyle(height=1.38),
                ),
                ft.Container(height=20),
                ft.Text(
                    "Um novo jeito de\nreconhecer as cores.",
                    size=12.5,
                    weight=ft.FontWeight.W_700,
                    color="#1E293B",
                    text_align=ft.TextAlign.CENTER,
                    style=ft.TextStyle(height=1.35),
                ),
            ],
        ),
    )

    bottom_section = ft.Container(
        padding=ft.Padding.only(bottom=38),
        alignment=ft.Alignment.CENTER,
        content=ft.Column(
            spacing=12,
            horizontal_alignment=ft.CrossAxisAlignment.CENTER,
            tight=True,
            controls=[
                ft.Container(
                    width=132,
                    height=4,
                    border_radius=4,
                    clip_behavior=ft.ClipBehavior.ANTI_ALIAS,
                    content=ft.ProgressBar(
                        width=132,
                        color=COLOR_PRIMARY,
                        bgcolor="#E2E8F0",
                    ),
                ),
                ft.Text(
                    "Preparando o IRIS...",
                    size=11.5,
                    weight=ft.FontWeight.W_500,
                    color=COLOR_TEXT_MUTED,
                    text_align=ft.TextAlign.CENTER,
                ),
            ],
        ),
    )

    return ft.View(
        route="/splash",
        bgcolor=COLOR_BG,
        padding=0,
        horizontal_alignment=ft.CrossAxisAlignment.CENTER,
        vertical_alignment=ft.MainAxisAlignment.SPACE_BETWEEN,
        controls=[
            ft.SafeArea(
                expand=True,
                content=ft.Container(
                    expand=True,
                    width=min(420, getattr(page, "width", 400) or 400),
                    content=ft.Column(
                        expand=True,
                        alignment=ft.MainAxisAlignment.SPACE_BETWEEN,
                        horizontal_alignment=ft.CrossAxisAlignment.CENTER,
                        controls=[
                            top_phrase,
                            center_section,
                            bottom_section,
                        ],
                    ),
                ),
            )
        ],
    )
