# 원본: https://github.com/jha0313/skills_repo (pr-review-lite/kit/review.py, 커밋 7047d5e, MIT, LICENSE 참고)
# plasurf-api에서 바꾼 것: local 명령만 남기고 외부 모델 호출, GitHub 조회와 게시와 병합(github 명령), REVIEW.md 초안 만들기(review-md 명령)를 지움. score()의 민감 경로에 우리 경로 추가, plasurf-docs 서브모듈과 REVIEW.md를 동작 변경으로 분류, incomplete_patch()에서 삭제된 파일은 patch가 없어도 완전한 것으로 봄.
"""Risk score and review table for a local Git diff. Python 3.11+, Git."""
import argparse
import html
import json
from pathlib import Path
import re
import subprocess
import sys

GRADES = {"low": "잎 / LOW", "medium": "중간 / MEDIUM", "high": "줄기 / HIGH"}
SIGNALS = {"green": "🟢 GREEN", "orange": "🟠 ORANGE", "red": "🔴 RED"}
SIGNAL_RANK = {grade: rank for rank, grade in enumerate(SIGNALS)}
RISK_SIGNALS = {"low": "green", "medium": "orange", "high": "red"}
ASSESSMENTS = {"intent": "의도 / Intent", "architecture": "아키텍처 / Architecture", "tests": "테스트 / Tests"}
SEVERITIES = {
    "blocking": "🔴 막음 / Blocking",
    "suggestion": "🟠 고치면 좋음 / Suggestion",
    "minor": "⚪ 사소 / Minor",
}
SEVERITY_RANK = {level: rank for rank, level in enumerate(SEVERITIES)}
CI_LABELS = {
    "passed": "CI 통과 / Passed",
    "pending": "CI 대기 / Pending",
    "failed": "CI 미통과 / Failed",
    "unknown": "CI 미확인 / Unverified",
}
HUNK = re.compile(r"^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@")


def command(args):
    try:
        return subprocess.run(
            args, capture_output=True, check=True,
        ).stdout
    except FileNotFoundError as error:
        raise ValueError("Git was not found. Install it and add it to PATH.") from error


def git(repo, *args):
    return command(["git", "--no-pager", "--literal-pathspecs", "-C", str(repo), *args])


def local_pr(repo, base, head, number, title, body):
    refs = []
    for option, ref in (("--base", base), ("--head", head)):
        try:
            resolved = git(repo, "rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}")
        except subprocess.CalledProcessError as error:
            raise ValueError(f"Could not resolve {option}. Check the local repository path and commit or branch name.") from error
        refs.append(resolved.decode().strip())
    base_sha, head_sha = refs
    try:
        merge_base = git(repo, "merge-base", base_sha, head_sha).decode().strip()
    except subprocess.CalledProcessError as error:
        raise ValueError("Base and head need a shared commit. Check the branches and fetch missing history.") from error
    if title is None:
        title = git(repo, "log", "-1", "--format=%s", head_sha).decode("utf-8", errors="replace").strip() or head
    comparison = (merge_base, head_sha)
    diff_options = ("--no-ext-diff", "--no-textconv", "--no-renames", "--no-color")
    stats = git(repo, "diff", *diff_options, "--numstat", "-z", *comparison, "--")
    files = []
    for record in stats.decode("utf-8", errors="replace").split("\0")[:-1]:
        plus, minus, path = record.split("\t", 2)
        patch = git(repo, "diff", *diff_options, "--unified=3", *comparison, "--", path)
        patch = patch.decode("utf-8", errors="replace")
        match = re.search(r"^@@ ", patch, re.MULTILINE)
        files.append({
            "filename": path, "additions": int(plus) if plus != "-" else 0,
            "deletions": int(minus) if minus != "-" else 0,
            "patch": patch[match.start():].rstrip("\n") if match else "",
            "binary": plus == "-",
        })
    return {
        "number": number, "title": title, "body": body, "state": "local",
        "base": {"ref": base, "sha": base_sha}, "head": {"ref": head, "sha": head_sha},
        "files": files,
    }


def score(files):
    paths = [
        path.lower()
        for file in files
        for path in (file["filename"], file.get("previous_filename"))
        if path
    ]
    sensitive = re.compile(
        r"(?:^|[/.\-_])(?:payments?|billing|checkout|refunds?|settlement|auth|"
        r"permissions?|migrations?|deploy|secrets?|workflows|"
        # plasurf-api: 보안 설정, worker가 정리하는 엔티티, 계약 기준 커밋, 리뷰 설정, 빌드 재료 (REVIEW.md "위험 경로")
        r"security|config|entity|plasurf-docs|review|coderabbit|codeowners|pr-review-lite|gradle|dockerfile)(?:$|[/.\-_])"
    )

    def presentation_or_tests(path):
        parts = re.split(r"[/._-]+", path)
        return (
            any(part in {"docs", "tests", "test", "spec", "snapshots", "locales", "i18n"}
                for part in parts)
            or path.endswith((".md", ".css", ".scss", ".svg"))
        )

    # plasurf-api: 서브모듈 포인터 plasurf-docs(계약 기준)와 REVIEW.md(리뷰 규칙)는 문서 확장자나 이름이어도 동작 변경으로 본다.
    behavior = [path for path in paths if path in ("plasurf-docs", "review.md") or not presentation_or_tests(path)]
    reasons = []
    if any(sensitive.search(path) for path in behavior):
        reasons.append((72, "민감한 동작 경로 변경 / sensitive behavior path"))
    elif behavior:
        reasons.append((32, "동작 코드 또는 설정 변경 / behavior or configuration"))
    elif files:
        reasons.append((8, "표시·문서·테스트 범위 / presentation, docs or tests"))
    churn = sum(file["additions"] + file["deletions"] for file in files)
    if churn > 200:
        reasons.append((12, "변경 200줄 초과 / more than 200 changed lines"))
    if len(files) > 10:
        reasons.append((10, "파일 10개 초과 / more than 10 files"))
    if any(incomplete_patch(file) for file in files):
        reasons.append((24, "텍스트 diff 확인 범위 제한 / incomplete text patch"))
    value = min(100, sum(points for points, _ in reasons))
    grade = "high" if value >= 70 else "medium" if value >= 25 else "low"
    return {"score": value, "grade": grade, "reasons": reasons}


def diff_rows(patch):
    old = new = None
    for text in patch.split("\n"):
        match = HUNK.match(text)
        if match:
            old, new = map(int, match.groups())
            yield ("hunk", None, None, text)
        elif old is not None and text.startswith("+"):
            yield ("add", None, new, text[1:])
            new += 1
        elif old is not None and text.startswith("-"):
            yield ("del", old, None, text[1:])
            old += 1
        elif old is not None and text.startswith(" "):
            yield ("context", old, new, text[1:])
            old += 1
            new += 1


def incomplete_patch(file):
    # plasurf-api: 삭제된 파일 중 API가 바뀐 줄을 0으로 보고한 것(빈 파일, 바이너리)은 볼 내용이 없어 완전하다.
    # 빈 .gitkeep을 지우면 patch가 없어 자동 리뷰가 통째로 빠졌다(PR #13). 삭제 줄이 있는데 patch가 없으면(큰 파일)
    # 지운 내용을 볼 수 없으니 그대로 막는다(PR #15 리뷰). 추가, 수정된 파일의 patch 누락도 그대로 막는다.
    if (file.get("status") == "removed" and not file.get("patch")
            and file.get("additions") == 0 and file.get("deletions") == 0):
        return False
    if file.get("binary") or ("binary" not in file and not file.get("patch")
                              and file.get("status") != "renamed"):
        return True
    expected = file["additions"] + file["deletions"]
    actual = sum(kind in {"add", "del"} for kind, *_ in diff_rows(file.get("patch") or ""))
    return actual != expected


def review_text(value, limit=1200):
    if not isinstance(value, str):
        raise ValueError("Review text must be a string.")
    value = " ".join(value.split())
    if not value or len(value) > limit:
        raise ValueError("Review text is empty or exceeds its limit.")
    return value


def validate_review(raw, files, *, allow_legacy=False):
    allowed = {
        (file["filename"], new)
        for file in files
        for kind, _, new, _ in diff_rows(file.get("patch") or "")
        if kind == "add"
    }
    review = {key: review_text(raw.get(key)) for key in ("intent", "architecture")}
    legacy = allow_legacy and "assessments" not in raw
    if not legacy:
        assessments = raw["assessments"]
        review["assessments"] = {}
        for key in ASSESSMENTS:
            item = assessments[key]
            grade = item["grade"]
            if grade not in SIGNALS:
                raise ValueError("Unknown assessment grade.")
            review["assessments"][key] = {
                "grade": grade, "reason_ko": review_text(item["reason_ko"], 90),
                "reason_en": review_text(item["reason_en"], 120),
            }
    comments = raw.get("comments")
    if not isinstance(comments, list):
        raise ValueError("Review comments must be an array.")
    anchored, unanchored_blockers = {}, []
    for comment in comments:
        path, line = comment.get("path"), comment.get("line")
        severity = comment.get("severity")
        if severity not in SEVERITIES and not (legacy and severity is None):
            raise ValueError("Unknown inline comment severity.")
        if not isinstance(path, str) or type(line) is not int or (path, line) not in allowed:
            if severity == "blocking":
                reason = review_text(comment.get("body"))
                if reason not in unanchored_blockers:
                    unanchored_blockers.append(reason)
            continue
        anchor = (path, line)
        prior = anchored.get(anchor)
        if prior and SEVERITY_RANK.get(prior.get("severity"), 3) <= SEVERITY_RANK.get(severity, 3):
            continue
        entry = {
            "path": path, "line": line, "body": review_text(comment.get("body"))
        }
        if severity is not None:
            entry["severity"] = severity
        anchored[anchor] = entry
    review["comments"] = sorted(anchored.values(), key=lambda item: SEVERITY_RANK.get(item.get("severity"), 3))[:5]
    if unanchored_blockers:
        review["unanchored_blockers"] = unanchored_blockers[:5]
    return review


def safe_md(value):
    value = html.escape(" ".join(value.split()), quote=False).replace("@", "＠")
    return re.sub(r"([\\`*_[\]~|!#])", r"\\\1", value)


def merge_allowed(overall, ci, *, awaiting_review=False):
    return ci == "passed" and overall in {"green", "orange"} and not awaiting_review


def review_summary(risk, review, ci, *, awaiting_review=False):
    risk_signal = RISK_SIGNALS[risk["grade"]]
    points = f"{risk['score']}/100"
    reasons_ko, reasons_en = [], []
    for value, label in risk["reasons"]:
        ko, en = label.split(" / ", 1)
        reasons_ko.append(f"{ko} +{value}")
        reasons_en.append(f"{en} +{value}")
    rows = [("위험 점수 / Risk", SIGNALS[risk_signal],
             " · ".join(reasons_ko) or "변경 없음", " · ".join(reasons_en) or "No changes")]
    signals = [risk_signal]
    assessments = (review or {}).get("assessments", {})
    for key, label in ASSESSMENTS.items():
        item = assessments.get(key)
        if item:
            signals.append(item["grade"])
            signal, ko, en = SIGNALS[item["grade"]], item["reason_ko"], item["reason_en"]
        else:
            signal, ko, en = "—", "평가 안 함", "Not assessed"
        if key == "tests":
            ci_ko, ci_en = CI_LABELS[ci].split(" / ", 1)
            ko, en = f"{ci_ko} · {ko}", f"CI {ci_en.lower()} · {en}"
        rows.append((label, signal, ko, en))

    comments = (review or {}).get("comments", [])
    unanchored = len((review or {}).get("unanchored_blockers", []))
    counts = {level: sum(comment.get("severity") == level for comment in comments) for level in SEVERITIES}
    blockers, suggestions, minor = (counts[level] for level in SEVERITIES)
    if blockers or unanchored:
        signals.append("red")
    elif suggestions:
        signals.append("orange")
    if assessments:
        inline_signal = SIGNALS["red"] if blockers or unanchored else SIGNALS["orange"] if suggestions else "⚪ MINOR" if minor else SIGNALS["green"]
        counts_md = " · ".join(f"{SEVERITIES[level].split()[0]} {n}" for level, n in counts.items() if n)
        ko, en = f"{len(comments)}건 {counts_md}".strip(), f"{len(comments)} inline"
        if unanchored:
            ko += f" · 줄 없는 막음 {unanchored}건"
            en += f" · {unanchored} unanchored blockers"
        rows.append(("인라인 지적 / Findings", inline_signal, ko, en))
    else:
        rows.append(("인라인 지적 / Findings", "—", "평가 안 함", "Not assessed"))

    overall = max(signals, key=SIGNAL_RANK.__getitem__)
    if merge_allowed(overall, ci, awaiting_review=awaiting_review):
        ko, en = "머지해도 돼요", "Ready to merge"
        if comments:
            label = "막지 않는" if suggestions else "사소한"
            ko += f"({label} 지적 {len(comments)}개는 코멘트로 남김)"
            en += f" ({len(comments)} non-blocking)"
    elif overall == "red":
        ko, en = "머지 보류", "Hold merge"
    elif awaiting_review:
        ko, en = "리뷰 미확인", "Review unavailable"
    else:
        ko, en = CI_LABELS[ci].split(" / ", 1)
        en = f"CI {en.lower()}"
    return overall, f"{SIGNALS[overall]} · {points} · {ko} / {en}", rows


def review_md(risk, review, source, ci="unknown", *, awaiting_review=False):
    _, headline, rows = review_summary(risk, review, ci, awaiting_review=awaiting_review)
    lines = [f"**{headline}**", "", "| 항목 / Item | 신호 / Signal | 이유 / Why |", "| --- | --- | --- |"]
    lines += [f"| {label} | {signal} | {safe_md(ko)}<br>{safe_md(en)} |" for label, signal, ko, en in rows]
    if review:
        lines += ["", "<details>", "<summary>의도·아키텍처 / Details</summary>", "",
                  f"**의도 / Intent** · {safe_md(review['intent'])}", "",
                  f"**아키텍처 / Architecture** · {safe_md(review['architecture'])}", "", "</details>"]
        for reason in review.get("unanchored_blockers", []):
            lines += ["", f"**🔴 막음 / Blocking** · {safe_md(reason)}"]
    lines += ["", source]
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    local = actions.add_parser("local", help="read an existing local Git diff")
    local.add_argument("repo", type=Path)
    local.add_argument("--base", required=True)
    local.add_argument("--head", required=True)
    local.add_argument("--number", type=int, default=1)
    local.add_argument("--title", help="PR title (defaults to the head commit subject)")
    local.add_argument("--body", default="")
    review_input = local.add_mutually_exclusive_group()
    review_input.add_argument("--fixture", type=Path, help="render an example review JSON")
    review_input.add_argument("--review-json", type=Path,
                              help="render your own review JSON")
    local.add_argument("--markdown", action="store_true", help="print the color table instead of JSON")
    args = parser.parse_args()
    try:
        pr = local_pr(args.repo, args.base, args.head, args.number, args.title, args.body)
        pr["risk"] = score(pr["files"])
        reviewed = args.fixture or args.review_json
        if reviewed:
            pr["review"] = validate_review(json.loads(reviewed.read_text()), pr["files"], allow_legacy=True)
            pr["review_source"] = "예시 출력 / Example output" if args.fixture else "로컬 리뷰 / Local review"
        if args.markdown:
            print(review_md(pr["risk"], pr.get("review"), pr.get("review_source", "위험 점수만 / Risk only")))
        else:
            print(json.dumps(pr, ensure_ascii=False, indent=2))
    except subprocess.CalledProcessError as error:
        sys.exit(f"Git could not read the diff (exit {error.returncode}). Check the checkout and its commit history.")
    except ValueError as error:
        sys.exit(str(error))
    except OSError:
        sys.exit("Could not read an input file. Check that the snapshot or fixture exists and is readable.")
    except (KeyError, TypeError, AttributeError):
        sys.exit("Review could not finish. Check the diff and the review JSON.")


if __name__ == "__main__":
    main()
