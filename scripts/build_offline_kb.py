#!/usr/bin/env python3
import gzip
import json
import os
import re
import unicodedata
import urllib.request
import pyarrow.parquet as pq

ASSETS_DIR = os.path.join("app", "src", "main", "assets")
os.makedirs(ASSETS_DIR, exist_ok=True)

VI_STOPWORDS = {
    "la", "gi", "nao", "ai", "o", "dau", "khi", "bao", "nhieu", "nhu", "the",
    "cua", "va", "cac", "nhung", "mot", "trong", "cho", "duoc", "co", "khong",
    "tai", "sao", "vi", "theo", "voi", "den", "tu", "nam", "ngay", "thang",
    "ong", "ba", "nguoi", "viec", "nay", "do", "hay", "cho", "biet", "hoi",
    "chau", "bac", "si", "em", "toi", "minh", "xin", "cam", "on"
}


def normalize_vi(text: str) -> str:
    if not text:
        return ""
    decomposed = unicodedata.normalize("NFD", text)
    stripped = "".join(
        ch for ch in decomposed if unicodedata.category(ch) != "Mn"
    )
    stripped = stripped.replace("đ", "d").replace("Đ", "D").lower()
    stripped = re.sub(r"[^a-z0-9\s]", " ", stripped)
    tokens = [t for t in stripped.split() if len(t) > 1 and t not in VI_STOPWORDS]
    return " ".join(tokens[:28])


def clean_one_line(text: str, max_len: int = 320) -> str:
    if not text:
        return ""
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) <= max_len:
        return text
    cut = text[:max_len]
    last_dot = max(cut.rfind(". "), cut.rfind("! "), cut.rfind("? "))
    if last_dot > 120:
        return cut[: last_dot + 1]
    return cut.rsplit(" ", 1)[0] + "..."


def extract_answer_sentence(context: str, answer: str, ans_start: int) -> str:
    if not context:
        return answer
    sentences = re.split(r"(?<=[.!?])\s+", context.strip())
    for s in sentences:
        if answer and answer in s:
            cleaned = clean_one_line(s, 300)
            if answer.lower() not in cleaned.lower()[: len(answer) + 5]:
                return clean_one_line(f"{answer}. {cleaned}", 320)
            return cleaned
    return clean_one_line(f"{answer}. {sentences[0] if sentences else ''}", 300)


def download_file(url: str, dest: str):
    print(f"Downloading {url} -> {dest}")
    req = urllib.request.Request(url, headers={"User-Agent": "XiaoxinOfflineBuilder/6.0"})
    with urllib.request.urlopen(req, timeout=60) as resp, open(dest, "wb") as out:
        out.write(resp.read())


def main():
    # 1. Download latest UAD-ng Android Debloat Database
    uad_path = os.path.join(ASSETS_DIR, "uad_lists.json")
    download_file(
        "https://raw.githubusercontent.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/main/resources/assets/uad_lists.json",
        uad_path,
    )
    with open(uad_path, "r", encoding="utf-8") as f:
        uad_data = json.load(f)
    uad_count = len(uad_data)
    print(f"Loaded UAD-ng packages: {uad_count}")

    entries = []
    seen_keys = set()

    def add_entry(norm_key: str, answer_str: str):
        if not norm_key or not answer_str or len(norm_key) < 3:
            return
        sig = norm_key[:60]
        if sig in seen_keys:
            return
        seen_keys.add(sig)
        entries.append((norm_key, answer_str.replace("\t", " ").replace("\n", " ")))

    # 2. Curated essential Xiaoxin Pad Pro & Vietnam quick facts
    curated = [
        ("xiaoxin pad pro 12 7 2025 cau hinh chip pin man hinh",
         "Lenovo Xiaoxin Pad Pro 12.7 bản 2025 trang bị vi xử lý MediaTek Dimensity 8300 (4nm), màn hình 12.7 inch độ phân giải 2.9K tần số quét 144Hz, 4 loa JBL Dolby Atmos và pin lớn 10.200 mAh sạc nhanh 45W."),
        ("cach tiet kiem pin xiaoxin pad pro man hinh 120hz",
         "Để tiết kiệm pin tối đa trên Xiaoxin Pad Pro 12.7, bạn nên để tần số quét cân bằng 120Hz, bật Tiểu Tân RAM Guard tự ngủ đông khi tắt màn hình, và gỡ các gói chạy ngầm quảng cáo như Aura AppCloud."),
        ("viet nam thu do dien tich dan so tinh thanh",
         "Thủ đô của Việt Nam là Hà Nội, thành phố đông dân nhất là Thành phố Hồ Chí Minh. Việt Nam có diện tích khoảng 331.212 km vuông nằm ở khu vực Đông Nam Á."),
        ("so dien thoai khan cap cap cuu cuu hoa cong an viet nam",
         "Các số điện thoại khẩn cấp tại Việt Nam: 113 là Công an, 114 là Cứu hỏa và Cứu nạn cứu hộ, 115 là Cấp cứu Y tế, 111 là Tổng đài bảo vệ trẻ em."),
    ]
    for k, v in curated:
        add_entry(normalize_vi(k), v)

    # 3. UIT-ViQuAD 2.0 (Vietnamese Wikipedia Encyclopedia + Factoid QA)
    viquad_urls = [
        "https://huggingface.co/datasets/taidng/UIT-ViQuAD2.0/resolve/main/data/train-00000-of-00001.parquet",
        "https://huggingface.co/datasets/taidng/UIT-ViQuAD2.0/resolve/main/data/validation-00000-of-00001.parquet",
    ]
    seen_titles = set()
    for idx, url in enumerate(viquad_urls):
        pq_file = f"viquad_{idx}.parquet"
        download_file(url, pq_file)
        table = pq.read_table(pq_file).to_pydict()
        n_rows = len(table["question"])
        for i in range(n_rows):
            title = str(table["title"][i] or "").strip()
            context = str(table["context"][i] or "").strip()
            question = str(table["question"][i] or "").strip()
            is_imp = bool(table.get("is_impossible", [False] * n_rows)[i])
            answers_obj = table.get("answers", [None] * n_rows)[i]

            # Add encyclopedia summary per unique Wikipedia article title
            if title and title not in seen_titles and len(context) > 40:
                seen_titles.add(title)
                summary = clean_one_line(context, 310)
                add_entry(normalize_vi(f"{title} {summary[:90]}"), summary)

            # Add QA pair if answerable
            if not is_imp and isinstance(answers_obj, dict):
                texts = answers_obj.get("text") or []
                starts = answers_obj.get("answer_start") or [0]
                if len(texts) > 0 and texts[0]:
                    ans_text = str(texts[0]).strip()
                    ans_start = int(starts[0]) if len(starts) > 0 else 0
                    rich_ans = extract_answer_sentence(context, ans_text, ans_start)
                    q_norm = normalize_vi(f"{title} {question}")
                    add_entry(q_norm, rich_ans)
        os.remove(pq_file)

    print(f"Entries after UIT-ViQuAD 2.0: {len(entries)}")

    # 4. Vietnamese Medical & Health QA (Clean concise subset)
    med_pq = "med_qa.parquet"
    download_file(
        "https://huggingface.co/datasets/hungnm/vietnamese-medical-qa/resolve/main/data/train-00000-of-00001.parquet",
        med_pq,
    )
    med_table = pq.read_table(med_pq).to_pydict()
    med_added = 0
    for q_raw, a_raw in zip(med_table["question"], med_table["answer"]):
        if med_added >= 4500:
            break
        q_str = str(q_raw or "").strip()
        a_str = str(a_raw or "").strip()
        if not q_str or not a_str:
            continue
        # Strip polite doctor greeting boilerplate for clean TTS reading
        a_str = re.sub(r"^(Chào bạn|Thân chào bạn|Chào cháu|Chào em)[,.\s!]*", "", a_str, flags=re.I)
        a_str = re.sub(r"(Để trả lời câu hỏi trên[,.\s]*bác sĩ xin giải đáp như sau[:\s]*)", "", a_str, flags=re.I)
        a_str = re.sub(r"(Trân trọng|Chúc bạn nhiều sức khỏe)[!.\s]*$", "", a_str, flags=re.I)
        a_clean = clean_one_line(a_str, 290)
        if len(a_clean) < 35:
            continue
        q_norm = normalize_vi(q_str)
        before_len = len(entries)
        add_entry(q_norm, a_clean)
        if len(entries) > before_len:
            med_added += 1
    os.remove(med_pq)

    print(f"Total Offline Knowledge Base entries compiled: {len(entries)} (Medical added: {med_added})")

    kb_gz_path = os.path.join(ASSETS_DIR, "offline_vi_kb.tsv.gz")
    with gzip.open(kb_gz_path, "wt", encoding="utf-8", compresslevel=9) as gz:
        for norm_k, ans in entries:
            gz.write(f"{norm_k}\t{ans}\n")

    meta = {
        "kb_entries": len(entries),
        "wiki_titles": len(seen_titles),
        "medical_entries": med_added,
        "uad_packages": uad_count,
        "speech_vocab_words": "50,000+ từ Tiếng Việt (Vosk Kaldi 0.4 + Grammar)",
        "version": "2026.11-ViQuAD2-UADng",
    }
    with open(os.path.join(ASSETS_DIR, "offline_kb_meta.json"), "w", encoding="utf-8") as mf:
        json.dump(meta, mf, ensure_ascii=False, indent=2)

    gz_size_mb = os.path.getsize(kb_gz_path) / (1024 * 1024)
    print(f"Successfully wrote {kb_gz_path} ({gz_size_mb:.2f} MB) and offline_kb_meta.json!")


if __name__ == "__main__":
    main()
