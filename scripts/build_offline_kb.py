#!/usr/bin/env python3
import collections
import gzip
import json
import math
import os
import re
import tarfile
import unicodedata
import urllib.request
import pyarrow.parquet as pq

ASSETS_DIR = os.path.join("app", "src", "main", "assets")
os.makedirs(ASSETS_DIR, exist_ok=True)

VI_STOPWORDS = {
    "la", "gi", "nao", "ai", "o", "dau", "khi", "bao", "nhieu", "nhu", "the",
    "cua", "va", "cac", "nhung", "mot", "trong", "cho", "duoc", "co", "khong",
    "tai", "sao", "vi", "theo", "voi", "den", "tu", "nam", "ngay", "thang",
    "ong", "ba", "nguoi", "viec", "nay", "do", "hay", "biet", "hoi",
    "chau", "bac", "si", "em", "toi", "minh", "xin", "cam", "on"
}


def normalize_raw_vi(text: str) -> str:
    if not text:
        return ""
    decomposed = unicodedata.normalize("NFD", text)
    stripped = "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")
    stripped = stripped.replace("đ", "d").replace("Đ", "D").lower()
    stripped = re.sub(r"[^a-z0-9\s]", " ", stripped)
    return re.sub(r"\s+", " ", stripped).strip()


def normalize_vi_keywords(text: str) -> str:
    raw = normalize_raw_vi(text)
    tokens = [t for t in raw.split() if len(t) > 1 and t not in VI_STOPWORDS]
    return " ".join(tokens[:30])


def clean_spoken_vi(text: str, max_len: int = 330) -> str:
    if not text:
        return ""
    # Strip markdown bullets/headers so TextToSpeech reads naturally
    text = re.sub(r"[#*`_~>]+", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) <= max_len:
        return text
    cut = text[:max_len]
    last_dot = max(cut.rfind(". "), cut.rfind("! "), cut.rfind("? "))
    if last_dot > 110:
        return cut[: last_dot + 1]
    return cut.rsplit(" ", 1)[0] + "..."


def extract_answer_sentence(context: str, answer: str) -> str:
    if not context:
        return answer
    sentences = re.split(r"(?<=[.!?])\s+", context.strip())
    for s in sentences:
        if answer and answer in s:
            cleaned = clean_spoken_vi(s, 300)
            if answer.lower() not in cleaned.lower()[: len(answer) + 5]:
                return clean_spoken_vi(f"{answer}. {cleaned}", 320)
            return cleaned
    return clean_spoken_vi(f"{answer}. {sentences[0] if sentences else ''}", 300)


def download_file(url: str, dest: str):
    print(f"Downloading {url} -> {dest}")
    req = urllib.request.Request(url, headers={"User-Agent": "XiaoxinAssistantBuilder/7.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(dest, "wb") as out:
        while True:
            chunk = resp.read(64 * 1024)
            if not chunk:
                break
            out.write(chunk)


def build_massive_voice_nlu_model() -> int:
    """
    Downloads Amazon Alexa MASSIVE 1.1 dataset, extracts 1.1/data/vi-VN.jsonl (16,521 Vietnamese
    voice assistant utterances across 60 intents), and trains a compact Multinomial Naive Bayes
    unigram + bigram intent classifier for on-device <0.5ms voice command classification.
    """
    tar_path = "massive_1.1.tar.gz"
    download_file(
        "https://amazon-massive-nlu-dataset.s3.amazonaws.com/amazon-massive-dataset-1.1.tar.gz",
        tar_path,
    )

    intent_doc_counts = collections.Counter()
    intent_token_counts = collections.defaultdict(collections.Counter)
    vocab_freq = collections.Counter()
    total_utt = 0

    with tarfile.open(tar_path, "r:gz") as tar:
        vi_member = None
        for m in tar.getmembers():
            if m.name.endswith("vi-VN.jsonl"):
                vi_member = m
                break
        if vi_member is None:
            raise RuntimeError("vi-VN.jsonl not found in MASSIVE archive")

        f = tar.extractfile(vi_member)
        for raw_line in f:
            obj = json.loads(raw_line.decode("utf-8"))
            intent = obj.get("intent", "").strip()
            utt = obj.get("utt", "").strip()
            if not intent or not utt:
                continue

            norm = normalize_raw_vi(utt)
            words = norm.split()
            if not words:
                continue

            feats = list(words)
            for i in range(len(words) - 1):
                feats.append(f"{words[i]}_{words[i+1]}")

            intent_doc_counts[intent] += 1
            total_utt += 1
            for feat in feats:
                intent_token_counts[intent][feat] += 1
                vocab_freq[feat] += 1

    os.remove(tar_path)
    print(f"Trained Voice Assistant NLU from {total_utt} Amazon MASSIVE vi-VN utterances across {len(intent_doc_counts)} intents!")

    # Keep features with freq >= 2 to keep model tiny & fast (~300 KB gzipped)
    kept_vocab = {feat for feat, cnt in vocab_freq.items() if cnt >= 2}
    vocab_size = max(1, len(kept_vocab))
    alpha = 0.5

    intents_list = sorted(intent_doc_counts.keys())
    priors = {}
    default_unk_logp = {}
    token_logp = collections.defaultdict(dict)

    for idx, intent in enumerate(intents_list):
        priors[intent] = round(math.log(intent_doc_counts[intent] / total_utt), 4)
        denom = sum(cnt for feat, cnt in intent_token_counts[intent].items() if feat in kept_vocab) + alpha * vocab_size
        unk_lp = round(math.log(alpha / denom), 4)
        default_unk_logp[intent] = unk_lp

        for feat, cnt in intent_token_counts[intent].items():
            if feat in kept_vocab:
                lp = round(math.log((cnt + alpha) / denom) - unk_lp, 4)
                if lp > 0.05:
                    token_logp[feat][str(idx)] = lp

    nlu_model = {
        "utterances_trained": total_utt,
        "intents": intents_list,
        "priors": [priors[i] for i in intents_list],
        "base_unk": [default_unk_logp[i] for i in intents_list],
        "weights": token_logp,
    }

    nlu_out = os.path.join(ASSETS_DIR, "voice_nlu_massive_vi.json.gz")
    with gzip.open(nlu_out, "wt", encoding="utf-8", compresslevel=9) as gz:
        json.dump(nlu_model, gz, ensure_ascii=False, separators=(",", ":"))

    print(f"Saved {nlu_out} ({os.path.getsize(nlu_out) / 1024:.1f} KB, vocab={vocab_size})")
    return total_utt


def main():
    # 1. Train Voice Assistant NLU Model from Amazon Alexa MASSIVE 1.1 (vi-VN)
    massive_count = build_massive_voice_nlu_model()

    # 2. Download UAD-ng Android Debloat Database
    uad_path = os.path.join(ASSETS_DIR, "uad_lists.json")
    download_file(
        "https://raw.githubusercontent.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/main/resources/assets/uad_lists.json",
        uad_path,
    )
    with open(uad_path, "r", encoding="utf-8") as f:
        uad_count = len(json.load(f))

    entries = []
    seen_keys = set()

    def add_entry(norm_key: str, answer_str: str):
        if not norm_key or not answer_str or len(norm_key) < 4:
            return
        sig = norm_key[:65]
        if sig in seen_keys:
            return
        seen_keys.add(sig)
        entries.append((norm_key, answer_str.replace("\t", " ").replace("\n", " ")))

    # 3. Curated Voice Assistant Persona & Tablet Knowledge
    curated = [
        ("tieu tan la ai ban ten gi gioi thieu ban than",
         "Mình là Tiểu Tân, trợ lý giọng nói AI Tiếng Việt chạy trực tiếp trên chiếc Lenovo Xiaoxin Pad Pro 12.7 2025 của bạn! Mình có thể dọn RAM, mở ứng dụng, đặt báo thức, hẹn giờ, chỉnh âm lượng và trả lời hơn 50.000 kiến thức cả khi không có mạng."),
        ("xiaoxin pad pro 12 7 2025 cau hinh chip pin man hinh",
         "Lenovo Xiaoxin Pad Pro 12.7 bản 2025 trang bị chip MediaTek Dimensity 8300 tiến trình 4nm, màn hình 12.7 inch 2.9K 144Hz, 4 loa JBL Dolby Atmos và viên pin 10.200 mAh sạc nhanh 45W."),
        ("so dien thoai khan cap cap cuu cuu hoa cong an viet nam",
         "Số điện thoại khẩn cấp tại Việt Nam: 113 gọi Công an, 114 gọi Cứu hỏa cứu nạn, 115 gọi Cấp cứu Y tế."),
    ]
    for k, v in curated:
        add_entry(normalize_vi_keywords(k), v)

    # 4. Vietnamese AI Voice Assistant Instruction Dataset (Alpaca-GPT4 Vietnamese + Multi-turn ChatAlpaca Vi)
    alpaca_file = "alpaca_gpt4_vi.json"
    download_file(
        "https://huggingface.co/datasets/5CD-AI/Vietnamese-alpaca-gpt4-gg-translated/resolve/main/alpaca_gpt4_data_vi.json",
        alpaca_file,
    )
    with open(alpaca_file, "r", encoding="utf-8") as af:
        alpaca_rows = json.load(af)
    os.remove(alpaca_file)

    assistant_instruct_added = 0
    for row in alpaca_rows:
        if assistant_instruct_added >= 18000:
            break
        inst = str(row.get("instruction_vi") or "").strip()
        inp = str(row.get("input_vi") or "").strip()
        out = str(row.get("output_vi") or "").strip()
        # Prefer self-contained spoken voice questions/instructions without long code blocks
        if not inst or not out or len(inp) > 60 or "```" in out or "def " in out or "#include" in out:
            continue
        if len(inst) < 8 or len(inst) > 180:
            continue
        q_full = f"{inst} {inp}".strip()
        ans_clean = clean_spoken_vi(out, 320)
        if len(ans_clean) < 20:
            continue
        before = len(entries)
        add_entry(normalize_vi_keywords(q_full), ans_clean)
        if len(entries) > before:
            assistant_instruct_added += 1

    print(f"Added {assistant_instruct_added} Vietnamese Alpaca-GPT4 AI Assistant responses!")

    # 5. Multi-turn Vietnamese Conversational Assistant (ChatAlpaca Vi)
    chat_file = "chatalpaca_vi.json"
    download_file(
        "https://huggingface.co/datasets/5CD-AI/Vietnamese-Multi-turn-Chat-Alpaca/resolve/main/vi_chatalpaca_cleaned.json",
        chat_file,
    )
    with open(chat_file, "r", encoding="utf-8") as cf:
        chat_rows = json.load(cf)
    os.remove(chat_file)

    chat_added = 0
    for item in chat_rows:
        if chat_added >= 5000:
            break
        convs = item.get("conversations") or []
        if len(convs) >= 2:
            q_msg = str(convs[0].get("value") or "").strip()
            a_msg = str(convs[1].get("value") or "").strip()
            if 8 <= len(q_msg) <= 160 and a_msg and "```" not in a_msg:
                ans_clean = clean_spoken_vi(a_msg, 310)
                if len(ans_clean) >= 20:
                    before = len(entries)
                    add_entry(normalize_vi_keywords(q_msg), ans_clean)
                    if len(entries) > before:
                        chat_added += 1

    print(f"Added {chat_added} Multi-turn Vietnamese Assistant dialogues!")

    # 6. UIT-ViQuAD 2.0 (Vietnamese Wikipedia Encyclopedia + Factoid QA)
    viquad_urls = [
        "https://huggingface.co/datasets/taidng/UIT-ViQuAD2.0/resolve/main/data/train-00000-of-00001.parquet",
        "https://huggingface.co/datasets/taidng/UIT-ViQuAD2.0/resolve/main/data/validation-00000-of-00001.parquet",
    ]
    seen_titles = set()
    wiki_added = 0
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

            if title and title not in seen_titles and len(context) > 40:
                seen_titles.add(title)
                summary = clean_spoken_vi(context, 310)
                before = len(entries)
                add_entry(normalize_vi_keywords(f"{title} {summary[:90]}"), summary)
                if len(entries) > before:
                    wiki_added += 1

            if not is_imp and isinstance(answers_obj, dict):
                texts = answers_obj.get("text") or []
                if len(texts) > 0 and texts[0]:
                    ans_text = str(texts[0]).strip()
                    rich_ans = extract_answer_sentence(context, ans_text)
                    before = len(entries)
                    add_entry(normalize_vi_keywords(f"{title} {question}"), rich_ans)
                    if len(entries) > before:
                        wiki_added += 1
        os.remove(pq_file)

    print(f"Added {wiki_added} Wikipedia ViQuAD 2.0 entries!")

    # 7. Vietnamese Medical & Health QA
    med_pq = "med_qa.parquet"
    download_file(
        "https://huggingface.co/datasets/hungnm/vietnamese-medical-qa/resolve/main/data/train-00000-of-00001.parquet",
        med_pq,
    )
    med_table = pq.read_table(med_pq).to_pydict()
    med_added = 0
    for q_raw, a_raw in zip(med_table["question"], med_table["answer"]):
        if med_added >= 4000:
            break
        q_str = str(q_raw or "").strip()
        a_str = str(a_raw or "").strip()
        if not q_str or not a_str:
            continue
        a_str = re.sub(r"^(Chào bạn|Thân chào bạn|Chào cháu|Chào em)[,.\s!]*", "", a_str, flags=re.I)
        a_str = re.sub(r"(Để trả lời câu hỏi trên[,.\s]*bác sĩ xin giải đáp như sau[:\s]*)", "", a_str, flags=re.I)
        a_str = re.sub(r"(Trân trọng|Chúc bạn nhiều sức khỏe)[!.\s]*$", "", a_str, flags=re.I)
        a_clean = clean_spoken_vi(a_str, 290)
        if len(a_clean) < 35:
            continue
        before = len(entries)
        add_entry(normalize_vi_keywords(q_str), a_clean)
        if len(entries) > before:
            med_added += 1
    os.remove(med_pq)

    kb_gz_path = os.path.join(ASSETS_DIR, "offline_vi_kb.tsv.gz")
    with gzip.open(kb_gz_path, "wt", encoding="utf-8", compresslevel=9) as gz:
        for norm_k, ans in entries:
            gz.write(f"{norm_k}\t{ans}\n")

    meta = {
        "kb_entries": len(entries),
        "assistant_dialogues": assistant_instruct_added + chat_added,
        "massive_voice_utterances": massive_count,
        "wiki_entries": wiki_added,
        "medical_entries": med_added,
        "uad_packages": uad_count,
        "version": "2026.11-VoiceAI-Pro",
    }
    with open(os.path.join(ASSETS_DIR, "offline_kb_meta.json"), "w", encoding="utf-8") as mf:
        json.dump(meta, mf, ensure_ascii=False, indent=2)

    print(f"DONE! Total KB={len(entries)} ({os.path.getsize(kb_gz_path)/(1024*1024):.2f} MB) + MASSIVE Voice Utterances={massive_count}")


if __name__ == "__main__":
    main()
