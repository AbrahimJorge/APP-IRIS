import sys
import os
import cv2
import base64
from collections import Counter
import numpy as np

from services.color_dataset import ColorDatasetService
from services.i18n_service import I18nService


sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))


class ImageService:
    def __init__(self, dataset_service: ColorDatasetService | None = None):
        self.dataset = dataset_service or ColorDatasetService()
        self.current_image = None
        self.image_path = None
        self.dataset.load()

    def load_image(self, file_path: str = None, image_bytes: bytes = None) -> dict | None:
        """Carrega e prepara a imagem para exibição e processamento (suporta caminho de arquivo ou bytes da memória)."""
        img = None
        raw_bytes = image_bytes

        if (raw_bytes is None or len(raw_bytes) == 0) and file_path:
            try:
                if os.path.exists(file_path):
                    with open(file_path, "rb") as f:
                        raw_bytes = f.read()
            except Exception as e:
                print(f"Erro ao ler bytes do arquivo {file_path}: {e}")

        if raw_bytes is not None and len(raw_bytes) > 0:
            try:
                import io
                from PIL import Image, ImageOps

                pil_img = Image.open(io.BytesIO(raw_bytes))
                pil_img = ImageOps.exif_transpose(pil_img)
                if pil_img.mode != "RGB":
                    pil_img = pil_img.convert("RGB")
                rgb_arr = np.array(pil_img)
                img = cv2.cvtColor(rgb_arr, cv2.COLOR_RGB2BGR)
            except Exception:
                try:
                    nparr = np.frombuffer(raw_bytes, np.uint8)
                    img = cv2.imdecode(nparr, cv2.IMREAD_COLOR)
                except Exception as e:
                    print(f"Erro ao decodificar bytes de imagem: {e}")

        if img is None and file_path:
            try:
                if os.path.exists(file_path):
                    img = cv2.imread(file_path, cv2.IMREAD_COLOR)
            except Exception as e:
                print(f"Erro ao ler imagem do arquivo {file_path}: {e}")

        if img is None or img.size == 0:
            return None

        if img.ndim == 2:
            img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
        elif img.ndim == 3 and img.shape[2] == 4:
            img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)

        self.current_image = img
        self.image_path = file_path

        h, w = img.shape[:2]
        if h <= 0 or w <= 0:
            self.current_image = None
            return None

        scale = min(360.0 / w, 380.0 / h, 1.0)
        display_w = max(50, int(w * scale))
        display_h = max(50, int(h * scale))

        display_img = cv2.resize(img, (display_w, display_h))
        success, buffer = cv2.imencode(".jpg", display_img, [cv2.IMWRITE_JPEG_QUALITY, 90])
        if not success:
            return None

        b64_str = base64.b64encode(buffer).decode("utf-8")
        data_uri = f"data:image/jpeg;base64,{b64_str}"

        return {
            "data_uri": data_uri,
            "display_width": display_w,
            "display_height": display_h,
            "original_width": w,
            "original_height": h,
        }

    def clear(self):
        """Limpa a imagem carregada da memória."""
        self.current_image = None
        self.image_path = None

    @staticmethod
    def _sanitize_norm(val) -> float | None:
        """Valida e limita uma coordenada normalizada ao intervalo [0.0, 1.0]."""
        try:
            if val is None:
                return None
            f = float(val)
            if np.isnan(f) or np.isinf(f):
                return None
            return max(0.0, min(1.0, f))
        except (ValueError, TypeError):
            return None

    def sample_point(self, norm_x: float, norm_y: float) -> dict | None:
        """Identifica a cor no ponto normalizado (0.0 a 1.0)."""
        if self.current_image is None or self.current_image.size == 0:
            return None

        nx = self._sanitize_norm(norm_x)
        ny = self._sanitize_norm(norm_y)
        if nx is None or ny is None:
            return None

        h, w = self.current_image.shape[:2]
        if h <= 0 or w <= 0:
            return None

        px = max(0, min(int(nx * w), w - 1))
        py = max(0, min(int(ny * h), h - 1))

        if self.current_image.ndim == 2:
            val = int(self.current_image[py, px])
            r, g, b = val, val, val
        elif self.current_image.ndim == 3 and self.current_image.shape[2] >= 3:
            pixel = self.current_image[py, px]
            b, g, r = int(pixel[0]), int(pixel[1]), int(pixel[2])
        else:
            return None

        family, tone_detail, hex_code = self.dataset.classify_color(r, g, b)
        specific_name = self.dataset.get_closest_color_name(r, g, b)

        return {
            "family": family,
            "tone_detail": tone_detail,
            "hex": hex_code,
            "specific_name": specific_name,
            "r": r,
            "g": g,
            "b": b,
        }

    def sample_area(self, norm_x0: float, norm_y0: float, norm_x1: float, norm_y1: float) -> list[dict]:
        """
        Analisa uma área retangular na imagem e retorna as cores predominantes
        baseado na lógica de analyze_region do projeto IRIS.
        """
        if self.current_image is None or self.current_image.size == 0:
            return []

        nx0 = self._sanitize_norm(norm_x0)
        ny0 = self._sanitize_norm(norm_y0)
        nx1 = self._sanitize_norm(norm_x1)
        ny1 = self._sanitize_norm(norm_y1)
        if None in (nx0, ny0, nx1, ny1):
            return []

        img = self.current_image
        if img.ndim == 2:
            img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
        elif img.ndim == 3 and img.shape[2] == 4:
            img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)

        h, w = img.shape[:2]
        if h <= 0 or w <= 0:
            return []

        x0 = max(0, min(int(min(nx0, nx1) * w), w - 1))
        x1 = max(0, min(int(round(max(nx0, nx1) * w)), w))
        y0 = max(0, min(int(min(ny0, ny1) * h), h - 1))
        y1 = max(0, min(int(round(max(ny0, ny1) * h)), h))

        if (x1 - x0) < 3 or (y1 - y0) < 3:
            return []

        region = img[y0:y1, x0:x1]
        if region.size == 0:
            return []

        pixels_bgr = region[:, :, :3].reshape(-1, 3).astype(np.int32)
        pixels_rgb = pixels_bgr[:, ::-1]

        if len(pixels_rgb) > 2000:
            idx = np.random.choice(len(pixels_rgb), 2000, replace=False)
            pixels_rgb = pixels_rgb[idx]
            pixels_bgr = pixels_bgr[idx]

        distances, indices = self.dataset.query(pixels_rgb)
        if indices is not None and self.dataset.names is not None:
            labels = self.dataset.names[indices]
            counter = Counter(labels)
            total = len(labels)
            if total == 0:
                return []

            results = []
            for label, count in counter.most_common(5):
                sel = labels == label
                mean_bgr = pixels_bgr[sel].mean(axis=0).astype(int)
                mr, mg, mb = int(mean_bgr[2]), int(mean_bgr[1]), int(mean_bgr[0])

                family, tone_detail, hex_code = self.dataset.classify_color(mr, mg, mb)
                pct = (count / total) * 100.0
                label_str = str(label)

                results.append({
                    "name": family,
                    "family": family,
                    "detail": f"{pct:.0f}% · {label_str} · {hex_code}",
                    "tone_detail": tone_detail,
                    "hex": hex_code,
                    "specific_name": label_str,
                    "pct": pct,
                })

            return results

        # Fallback caso o dataset esteja indisponível (agrupa por família de cor)
        unknown_label = I18nService.get_instance().t("color_unknown", "Desconhecido")
        family_groups = {}
        total = len(pixels_rgb)
        if total == 0:
            return []

        for idx_p in range(total):
            pr, pg, pb = int(pixels_rgb[idx_p, 0]), int(pixels_rgb[idx_p, 1]), int(pixels_rgb[idx_p, 2])
            fam, _, _ = self.dataset.classify_color(pr, pg, pb)
            family_groups.setdefault(fam, []).append((pr, pg, pb))

        sorted_groups = sorted(family_groups.items(), key=lambda kv: len(kv[1]), reverse=True)[:5]
        results = []
        for fam, rgb_list in sorted_groups:
            arr_rgb = np.array(rgb_list, dtype=np.float64)
            mr, mg, mb = int(arr_rgb[:, 0].mean()), int(arr_rgb[:, 1].mean()), int(arr_rgb[:, 2].mean())
            family, tone_detail, hex_code = self.dataset.classify_color(mr, mg, mb)
            pct = (len(rgb_list) / total) * 100.0
            results.append({
                "name": family,
                "family": family,
                "detail": f"{pct:.0f}% · {unknown_label} · {hex_code}",
                "tone_detail": tone_detail,
                "hex": hex_code,
                "specific_name": unknown_label,
                "pct": pct,
            })
        return results
