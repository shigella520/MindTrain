#!/usr/bin/env python3
"""Portable repository check for Skill metadata, UI configuration, tool references and answer-leak wording."""

import argparse
import importlib.util
import re
from pathlib import Path

import yaml

# Backticked identifiers with these verb prefixes are treated as MCP tool names.
TOOL_VERBS = (
    "apply", "configure", "confirm", "create", "delete", "discard", "finish", "get", "list", "preview",
    "read", "record", "reject", "remove", "restore", "revise", "search", "submit", "sync",
)
TOOL_REFERENCE = re.compile(r"`((?:{})_[a-z0-9_]+)`".format("|".join(TOOL_VERBS)))

# An example answer such as "例如：A,C", "e.g. \"AC\"" or "回复 AB" can disclose the answer count or option set.
# Option ranges such as "A-D" and words that merely start with A-D are not examples.
_EXAMPLE_TRIGGER = (
    r"(?:例如|比如|譬如|如|示例|回复|回答|输入|作答|选择|"
    r"\b(?i:e\.g\.?|eg|for example|for instance|such as|like|reply(?: with)?|respond(?: with)?|answer(?: with)?|"
    r"type|enter))"
)
_LETTERS = r"[A-D](?:\s*[,，、/;；和与及&+ ]\s*[A-D]|[A-D])*"
ANSWER_EXAMPLE = re.compile(
    _EXAMPLE_TRIGGER + r"\s*[:：]?\s*[\"“”'‘’`「『(（]?\s*(" + _LETTERS + r")(?![A-Za-z0-9\-–~])"
)


def load_bridge_tool_names(skill_dir):
    bridge = skill_dir.resolve().parents[1] / "scripts" / "mindtrain_mcp_bridge.py"
    spec = importlib.util.spec_from_file_location("mindtrain_mcp_bridge_for_validation", bridge)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return {definition["name"] for definition in module.tool_definitions()}


def skill_documents(skill_dir):
    return [skill_dir / "SKILL.md"] + sorted((skill_dir / "references").glob("*.md"))


def unknown_tool_references(text, tool_names):
    return sorted({name for name in TOOL_REFERENCE.findall(text) if name not in tool_names})


def answer_example_leaks(text):
    leaks = []
    for line_number, line in enumerate(text.splitlines(), 1):
        for match in ANSWER_EXAMPLE.finditer(line):
            leaks.append((line_number, match.group(0).strip()))
    return leaks


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("skill_dir")
    args = parser.parse_args()
    skill_dir = Path(args.skill_dir)
    text = (skill_dir / "SKILL.md").read_text(encoding="utf-8")
    if not text.startswith("---\n") or "\n---\n" not in text[4:]:
        raise SystemExit("SKILL.md must start with YAML frontmatter")
    _, frontmatter, body = text.split("---", 2)
    metadata = yaml.safe_load(frontmatter)
    if set(metadata) != {"name", "description"}:
        raise SystemExit("SKILL.md frontmatter must contain only name and description")
    if metadata["name"] != skill_dir.name:
        raise SystemExit("skill name must match directory name")
    if not metadata["description"] or not body.strip():
        raise SystemExit("skill description and body must not be empty")
    interface = yaml.safe_load((skill_dir / "agents/openai.yaml").read_text(encoding="utf-8"))["interface"]
    if f"${metadata['name']}" not in interface.get("default_prompt", ""):
        raise SystemExit("default_prompt must mention the Skill by $name")

    tool_names = load_bridge_tool_names(skill_dir)
    problems = []
    for document in skill_documents(skill_dir):
        content = document.read_text(encoding="utf-8")
        relative = document.relative_to(skill_dir)
        for name in unknown_tool_references(content, tool_names):
            problems.append(f"{relative}: references unknown tool `{name}`")
        for line_number, example in answer_example_leaks(content):
            problems.append(
                f"{relative}:{line_number}: example answer combination may leak the answer count: {example!r}; "
                "use neutral wording such as 请回复选项字母，可用逗号分隔"
            )
    if problems:
        raise SystemExit("\n".join(problems))
    print("Skill metadata, interface, tool references and answer prompts are valid.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
