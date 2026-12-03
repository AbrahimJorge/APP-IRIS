import os
import colorsys
import ssl
import threading
import numpy as np
import pandas as pd

from scipy.spatial import KDTree
from services.i18n_service import I18nService
from services.constants.dataset_constants import *


class ColorDatasetService:
    _instance = None
    _lock = threading.RLock()

    def __new__(cls):
        if cls._instance is None:
            with cls._lock:
                if cls._instance is None:
                    cls._instance = super(ColorDatasetService, cls).__new__(cls)
                    cls._instance.tree = None
                    cls._instance.names = None
                    cls._instance.hexes = None
                    cls._instance.is_loaded = False
                    cls._instance._load_attempted = False
        return cls._instance

    def _resolve_csv_path(self) -> str:
        """Localiza o caminho do arquivo CSV do dataset considerando variáveis de ambiente e constantes."""
        if CSV_PATH and os.path.exists(CSV_PATH):
            return CSV_PATH
        flet_assets = os.environ.get("FLET_ASSETS_DIR", "")
        candidates = [
            CSV_PATH,
            os.path.join(flet_assets, "colors.csv") if flet_assets else "",
            os.path.join(flet_assets, "assets", "colors.csv") if flet_assets else "",
            os.path.join(os.getcwd(), "assets", "colors.csv"),
            os.path.join("assets", "colors.csv"),
        ]
        for path in candidates:
            if path and os.path.exists(path):
                return path
        return CSV_PATH

    def load(self, force: bool = False) -> bool:
        """Carrega a base de dados de cores (localmente ou via GitHub)."""
        with self._lock:
            if self.is_loaded and not force and self.tree is not None:
                return True

            self._load_attempted = True
            try:
                csv_path = self._resolve_csv_path()
                if csv_path and os.path.exists(csv_path):
                    df = pd.read_csv(csv_path)
                else:
                    ssl._create_default_https_context = ssl._create_unverified_context
                    df = pd.read_csv(GITHUB_URL, names=["Name", "Hex", "R", "G", "B"])

                required_cols = {"Name", "Hex", "R", "G", "B"}
                if not required_cols.issubset(set(df.columns)):
                    raise ValueError(f"Colunas obrigatórias ausentes no dataset: {df.columns.tolist()}")

                df = df.dropna(subset=["Name", "Hex", "R", "G", "B"])
                if df.empty:
                    raise ValueError("Dataset de cores está vazio.")

                rgb_values = df[["R", "G", "B"]].astype(float).values
                self.names = df["Name"].astype(str).values
                self.hexes = df["Hex"].astype(str).values
                self.tree = KDTree(rgb_values)
                self.is_loaded = True
                print("Dataset de cores carregado com sucesso!")
                return True
            except Exception as e:
                print(f"Erro ao carregar dataset de cores: {e}")
                self.tree = None
                self.names = None
                self.hexes = None
                self.is_loaded = False
                return False

    load_dataset = load

    def _ensure_loaded(self) -> bool:
        """Garante que o dataset foi inicializado antes de consultar o KDTree."""
        if self.is_loaded and self.tree is not None and self.names is not None:
            return True
        if not self._load_attempted:
            return self.load()
        return False

    @staticmethod
    def _sanitize_channel(value) -> int:
        """Converte e limita um canal RGB ao intervalo válido [0, 255]."""
        try:
            if value is None or (isinstance(value, float) and np.isnan(value)):
                return 0
            return max(0, min(255, int(round(float(value)))))
        except (ValueError, TypeError):
            return 0

    def get_closest_color_name(self, r: int, g: int, b: int) -> str:
        """Retorna o nome específico da cor mais próxima pelo KDTree."""
        r_clean = self._sanitize_channel(r)
        g_clean = self._sanitize_channel(g)
        b_clean = self._sanitize_channel(b)

        with self._lock:
            self._ensure_loaded()
            if self.tree is None or self.names is None or len(self.names) == 0:
                return I18nService.get_instance().t("color_unknown", "Desconhecido")
            try:
                _, index = self.tree.query((r_clean, g_clean, b_clean))
                idx = int(index)
                if 0 <= idx < len(self.names):
                    return str(self.names[idx])
            except Exception as e:
                print(f"Erro ao consultar KDTree para ({r_clean}, {g_clean}, {b_clean}): {e}")
            return I18nService.get_instance().t("color_unknown", "Desconhecido")

    def query(self, pixels_rgb):
        """Consulta múltiplos pixels RGB simultaneamente."""
        with self._lock:
            self._ensure_loaded()
            if self.tree is None or pixels_rgb is None:
                return None, None
            try:
                arr = np.asarray(pixels_rgb, dtype=np.float64)
                if arr.size == 0:
                    return None, None
                if arr.ndim == 1:
                    if arr.shape[0] != 3:
                        return None, None
                elif arr.ndim == 2:
                    if arr.shape[1] != 3:
                        return None, None
                else:
                    return None, None

                arr = np.clip(np.nan_to_num(arr, nan=0.0, posinf=255.0, neginf=0.0), 0.0, 255.0)
                return self.tree.query(arr)
            except Exception as e:
                print(f"Erro na consulta em lote ao KDTree: {e}")
                return None, None

    def get_names_by_indices(self, indices) -> list[str]:
        """Retorna a lista de nomes de cores correspondentes aos índices do KDTree."""
        with self._lock:
            self._ensure_loaded()
            if self.names is None or indices is None:
                return []
            unknown = I18nService.get_instance().t("color_unknown", "Desconhecido")
            try:
                idx_arr = np.atleast_1d(indices)
                result = []
                n_names = len(self.names)
                for idx in idx_arr:
                    i = int(idx)
                    if 0 <= i < n_names:
                        result.append(str(self.names[i]))
                    else:
                        result.append(unknown)
                return result
            except Exception:
                return []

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
        r = self._sanitize_channel(r)
        g = self._sanitize_channel(g)
        b = self._sanitize_channel(b)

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

        elif h_deg < 195:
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
            if l <= 0.26:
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
