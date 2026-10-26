import os
import colorsys
import ssl
import pandas as pd

from scipy.spatial import KDTree
from services.i18n_service import I18nService
from services.constants.dataset_constants import *

class ColorDatasetService:
    _instance = None

    def __new__(cls):
        if cls._instance is None:
            cls._instance = super(ColorDatasetService, cls).__new__(cls)
            cls._instance.tree = None
            cls._instance.names = None
            cls._instance.hexes = None
            cls._instance.is_loaded = False
        return cls._instance

    def load(self) -> bool:
        """Carrega a base de dados de cores (localmente ou via GitHub)."""
        if self.is_loaded:
            return True

        try:
            if os.path.exists(CSV_PATH):
                df = pd.read_csv(CSV_PATH)
            else:
                ssl._create_default_https_context = ssl._create_unverified_context
                df = pd.read_csv(GITHUB_URL, names=["Name", "Hex", "R", "G", "B"])

            self.names = df["Name"].values
            self.hexes = df["Hex"].values
            self.tree = KDTree(df[["R", "G", "B"]].values)
            self.is_loaded = True
            print("Dataset de cores carregado com sucesso!")
            return True
        except Exception as e:
            print(f"Erro ao carregar dataset de cores: {e}")
            return False

    def get_closest_color_name(self, r: int, g: int, b: int) -> str:
        """Retorna o nome específico da cor mais próxima pelo KDTree."""
        if not self.tree:
            return I18nService.get_instance().t("color_unknown", "Desconhecido")
        _, index = self.tree.query((r, g, b))
        return self.names[index]

    def query(self, pixels_rgb):
        """Consulta múltiplos pixels RGB simultaneamente."""
        if not self.tree:
            return None, None
        return self.tree.query(pixels_rgb)


def classify_color(self, r: int, g: int, b: int) -> tuple[str, str, str]:
    """
    Classifica uma cor em família, nome específico e hexadecimal.

    Exemplos:
        ('Azul Claro', 'Sky Blue · #87CEEB', '#87CEEB')
        ('Azul Escuro', 'Navy Blue · #000080', '#000080')
        ('Vinho Escuro', 'Burgundy · #800020', '#800020')

    Retorno:
        (familia, detalhe, hex_code)
    """

    r = max(0, min(255, int(r)))
    g = max(0, min(255, int(g)))
    b = max(0, min(255, int(b)))

    hex_code = f"#{r:02X}{g:02X}{b:02X}"
    specific_name = self.get_closest_color_name(r, g, b)
    detail = f"{specific_name} · {hex_code}"

    rn, gn, bn = r / 255.0, g / 255.0, b / 255.0
    h, l, s = colorsys.rgb_to_hls(rn, gn, bn)
    h_deg = h * 360.0

    # 1. Cores neutras
    if l <= 0.10:
        return "Preto", detail, hex_code

    if l >= 0.94 and s <= 0.20:
        return "Branco", detail, hex_code

    if s <= 0.12:
        if l < 0.35:
            family = "Cinza Escuro"
        elif l > 0.72:
            family = "Cinza Claro"
        else:
            family = "Cinza"

        return family, detail, hex_code

    # 2. Famílias especiais: Marrom, Bege e Vinho

    # Vinho: vermelho escuro com tendência ao magenta
    if (
        (h_deg >= 330 or h_deg < 15)
        and 0.10 < l < 0.43
        and s >= 0.25
        and r > g
        and r > b
    ):
        family = "Vinho"

    # Marrom: tons quentes de baixa luminosidade
    elif (
        10 <= h_deg < 55
        and l < 0.43
        and s >= 0.18
    ):
        family = "Marrom"

    # Bege: tons claros, quentes e pouco saturados
    elif (
        20 <= h_deg < 65
        and l >= 0.58
        and s < 0.55
    ):
        family = "Bege"

    # 3. Famílias cromáticas
    elif h_deg < 15 or h_deg >= 345:
        family = "Vermelho"

    elif h_deg < 45:
        family = "Laranja"

    elif h_deg < 65:
        family = "Amarelo"

    elif h_deg < 165:
        family = "Verde"

    elif h_deg < 200:
        family = "Ciano"

    elif h_deg < 260:
        family = "Azul"

    elif h_deg < 300:
        family = "Roxo"

    else:
        family = "Rosa"

    # 4. Tonalidade (claro / escuro)
    # Marrom, Bege e Vinho possuem regras próprias.
    if family == "Marrom":
        if l < 0.24:
            family = "Marrom Escuro"
        elif l > 0.36:
            family = "Marrom Claro"

    elif family == "Vinho":
        if l < 0.23:
            family = "Vinho Escuro"
        elif l > 0.35:
            family = "Vinho Claro"

    elif family == "Bege":
        if l > 0.80:
            family = "Bege Claro"
        elif l < 0.65:
            family = "Bege Escuro"

    else:
        if l < 0.30:
            family += " Escuro"
        elif l > 0.70:
            family += " Claro"

    return family, detail, hex_code

