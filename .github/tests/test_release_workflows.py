"""Check release cleanup retries without network access."""

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[2]


def step_script(workflow, step):
    text = (ROOT / '.github/workflows' / workflow).read_text()
    body = text.split(f'- name: {step}\n', 1)[1].split('        run: |\n', 1)[1]
    lines = []
    for line in body.splitlines():
        if line and not line.startswith('          '):
            break
        lines.append(line[10:])
    return '\n'.join(lines)


class ReleaseWorkflowsTest(unittest.TestCase):
    def test_failed_publication_retains_packages_for_retry(self):
        for workflow, job, step in (
            ('release.yml', 'cleanup-artifacts', 'Delete artifacts from this run'),
        ):
            text = (ROOT / '.github/workflows' / workflow).read_text()
            condition = re.search(rf'(?ms)^  {job}:\n.*?^    if: ([^\n]+)$', text)[1]
            script = step_script(workflow, step)
            for failed_result in ('failure', 'cancelled', 'skipped'):
                with self.subTest(workflow=workflow, result=failed_result), tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    package = root / 'package'
                    package.write_bytes(b'successful build output')
                    gh = root / 'gh'
                    gh.write_text(textwrap.dedent('''\
                        #!/bin/bash
                        if [[ " $* " == *" --method DELETE "* || "$1 $2" == 'release delete' ]]; then
                          rm -f "$PACKAGE"
                        elif [[ "$1 $2" == 'release view' ]]; then
                          test -f "$PACKAGE"
                        else
                          echo 123
                        fi
                        '''))
                    gh.chmod(0o755)
                    for publication in (failed_result, 'success'):
                        guard = condition.replace('always()', 'true').replace(
                            'needs.prepare.outputs.should-release', "'true'"
                        ).replace('needs.publish.result', repr(publication))
                        result = subprocess.run(
                            ['bash', '-c', f'if [[ {guard} ]]; then\n{script}\nfi'],
                            cwd=root, capture_output=True, text=True, env={
                                **os.environ, 'PATH': f'{root}:{os.environ["PATH"]}',
                                'PACKAGE': str(package), 'GITHUB_REPOSITORY': 'test/repo',
                                'GITHUB_RUN_ID': '123', 'STAGING_RELEASE_TAG': 'tester-package-staging',
                            },
                        )
                        self.assertEqual(0, result.returncode, result.stderr)
                        self.assertEqual(publication != 'success', package.exists())
                        if package.exists():
                            self.assertEqual(b'successful build output', package.read_bytes())


if __name__ == '__main__':
    unittest.main()
