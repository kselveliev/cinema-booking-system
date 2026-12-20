#!/usr/bin/env python3
"""Checks that relative Markdown links (and #anchors) in the repository resolve. Exit 1 on any broken link."""
import os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SKIP_DIRS = {'.git', 'target', 'node_modules', '.idea'}
LINK = re.compile(r'(?<!!)\[[^\]]*\]\(([^)\s]+)\)')

def slug(heading):
    s = heading.strip().lower()
    s = re.sub(r'[`*_]', '', s)
    s = re.sub(r'[^\w\- ]', '', s)
    return s.replace(' ', '-')

def anchors(path):
    found, in_code = set(), False
    with open(path, encoding='utf-8') as f:
        for line in f:
            if line.startswith('```'):
                in_code = not in_code
            elif not in_code and line.startswith('#'):
                found.add(slug(line.lstrip('#')))
    return found

errors = 0
for dirpath, dirnames, filenames in os.walk(ROOT):
    dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
    for name in filenames:
        if not name.endswith('.md'):
            continue
        path = os.path.join(dirpath, name)
        text = open(path, encoding='utf-8').read()
        text = re.sub(r'```.*?```', '', text, flags=re.S)  # ignore code blocks
        for target in LINK.findall(text):
            if re.match(r'^[a-z]+:', target):
                continue  # external (checked by lychee in CI)
            file_part, _, anchor = target.partition('#')
            dest = os.path.normpath(os.path.join(dirpath, file_part)) if file_part else path
            rel = os.path.relpath(path, ROOT)
            if not os.path.exists(dest):
                print(f'{rel}: broken link -> {target}'); errors += 1
            elif anchor and dest.endswith('.md') and anchor not in anchors(dest):
                print(f'{rel}: missing anchor -> {target}'); errors += 1
print(f'link check: {errors} problem(s)')
sys.exit(1 if errors else 0)
