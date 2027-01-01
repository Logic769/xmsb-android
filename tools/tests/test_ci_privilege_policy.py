"""Privilege and credential-isolation policy for .github/workflows/android-ci.yml.

Parses the workflow YAML and checks each job structurally (not substring-only):
read-only permissions, credential persistence off, no PR signing/release path,
branch filters, and a strict diagnostic-artifact whitelist.
"""
from __future__ import annotations

import re
import unittest
from pathlib import Path
from typing import Any

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / '.github' / 'workflows' / 'android-ci.yml'

EXPECTED_BRANCHES = ['main', 'ci/android-gate', 'repair/android-20270102-014149', 'fix/android-ci-20270102-014149']
EXPECTED_PR_TYPES = ['opened', 'synchronize', 'reopened']
ALLOWED_EVENTS = {'push', 'pull_request', 'workflow_dispatch'}


def _event_block(data: dict[str, Any]) -> dict[str, Any]:
    # PyYAML follows YAML 1.1 and decodes an unquoted "on" key as boolean True.
    if 'on' in data:
        return data['on']
    if True in data:
        return data[True]
    raise AssertionError('workflow has no on: trigger block')


def _walk_strings(node: Any):
    if isinstance(node, str):
        yield node
    elif isinstance(node, dict):
        for key, value in node.items():
            if isinstance(key, str):
                yield key
            yield from _walk_strings(value)
    elif isinstance(node, list):
        for item in node:
            yield from _walk_strings(item)


def _step_flag(step: dict[str, Any], key: str) -> Any:
    with_block = step.get('with')
    return with_block.get(key) if isinstance(with_block, dict) else None


class CiPrivilegePolicyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.raw = WORKFLOW.read_text(encoding='utf-8')
        cls.data = yaml.safe_load(cls.raw)
        assert isinstance(cls.data, dict)
        cls.jobs = cls.data['jobs']
        assert isinstance(cls.jobs, dict)

    def test_yaml_parses_with_expected_jobs(self) -> None:
        self.assertEqual(set(self.jobs), {'build', 'instrumentation', 'rc-release'})
        for job_id, job in self.jobs.items():
            self.assertIsInstance(job, dict, job_id)
            self.assertIsInstance(job.get('steps'), list, job_id)
            self.assertGreater(len(job['steps']), 0, job_id)

    def test_trigger_branch_filters_match_policy(self) -> None:
        on_block = _event_block(self.data)
        self.assertIsInstance(on_block, dict)
        self.assertEqual(set(on_block), ALLOWED_EVENTS)
        self.assertNotIn('pull_request_target', self.raw)
        self.assertFalse(any(str(key).endswith('_target') for key in on_block))
        push = on_block['push']
        pull = on_block['pull_request']
        self.assertEqual(push['branches'], EXPECTED_BRANCHES)
        self.assertEqual(pull['branches'], EXPECTED_BRANCHES)
        self.assertEqual(pull['types'], EXPECTED_PR_TYPES)
        self.assertIn('workflow_dispatch', on_block)

    def test_top_level_and_every_job_permissions_are_contents_read_only(self) -> None:
        top = self.data.get('permissions')
        self.assertEqual(top, {'contents': 'read'})
        for job_id, job in self.jobs.items():
            self.assertIn('permissions', job, f'{job_id} must declare explicit permissions')
            perms = job['permissions']
            self.assertEqual(perms, {'contents': 'read'}, f'{job_id} must be contents: read only')
            self.assertNotIn('write', str(perms), job_id)
            effective = job.get('permissions', top)
            self.assertEqual(effective, {'contents': 'read'}, job_id)

    def test_every_job_checks_out_with_persist_credentials_false(self) -> None:
        for job_id, job in self.jobs.items():
            uses_steps = [step for step in job['steps'] if 'uses' in step]
            self.assertGreater(len(uses_steps), 0, job_id)
            first = uses_steps[0]
            self.assertEqual(
                _step_flag(first, 'persist-credentials'),
                False,
                f'{job_id} checkout must set persist-credentials: false',
            )
            for step in job['steps']:
                if 'persist-credentials' in (step.get('with') or {}):
                    self.assertIs(
                        _step_flag(step, 'persist-credentials'),
                        False,
                        f'{job_id} step {step.get("name")!r} must not persist credentials',
                    )

    def test_no_secret_or_signing_material_references_in_any_job(self) -> None:
        forbidden = [
            'secrets.',
            'XMSB_RELEASE',
            'keystore',
            'keytool',
            'releaseStoreFile',
            'releaseStorePassword',
            'releaseKeyAlias',
            'releaseKeyPassword',
            'base64 -d',
            'signed-release',
            'gh release',
            'GH_TOKEN',
            'github.token',
            'GITHUB_TOKEN',
            '-Pxmsb.release',
        ]
        for job_id, job in self.jobs.items():
            for text in _walk_strings(job):
                for needle in forbidden:
                    self.assertNotIn(needle, text, f'{job_id} contains forbidden {needle!r}')

    def test_pr_job_is_diagnostic_only_without_release_actions(self) -> None:
        job = self.jobs['rc-release']
        job_text = '\n'.join(_walk_strings(job))
        self.assertNotIn('gh release', job_text)
        self.assertNotIn('contents: write', job_text)
        self.assertIsNone(job.get('permissions', {}).get('write'))
        self.assertIn("github.event_name == 'pull_request'", job['if'])
        self.assertNotIn('push', job['if'])
        self.assertNotIn('head.repo', job_text)
        self.assertNotIn('can_publish', job_text)
        self.assertNotIn('RELEASE_NOTES', job_text)
        self.assertNotIn('apk-verification.json', job_text)

        build_steps = [step for step in job['steps'] if 'build_rc' == step.get('id')]
        self.assertEqual(len(build_steps), 1)
        build_step = build_steps[0]
        self.assertEqual(build_step.get('env'), {'RC_TAG': '${{ steps.meta.outputs.tag }}'})
        run_script = build_step['run']
        self.assertIn('./gradlew :app:assembleDebug :app:assembleRelease', run_script)
        self.assertNotIn('-Pxmsb.release', run_script)
        self.assertIn('--mode unsigned-diagnostic', job_text)
        self.assertIn('tools/write_rc_verification.py', job_text)
        self.assertNotIn('apksigner verify', job_text)

        verify_steps = [step for step in job['steps'] if 'write_rc_verification.py' in step.get('run', '')]
        self.assertEqual(len(verify_steps), 1)
        self.assertIn('--mode unsigned-diagnostic', verify_steps[0]['run'])
        self.assertNotIn('signed-release', verify_steps[0]['run'])

    def test_same_repo_and_fork_equivalent_paths_have_identical_read_only_policy(self) -> None:
        # Neither workflow-level nor job-level conditions branch on head.repo/base.repo,
        # and no job can read repository secrets or mint a write token. Therefore a
        # same-repository PR and a fork PR (fork-equivalent) both execute the same
        # read-only diagnostic path and neither can sign or publish a release.
        for context in (
            {'head_repo': 'Logic769/xmsb-android', 'base_repo': 'Logic769/xmsb-android'},
            {'head_repo': 'untrusted-fork/xmsb-android', 'base_repo': 'Logic769/xmsb-android'},
        ):
            self.assertEqual(context['base_repo'], 'Logic769/xmsb-android')
            on_block = _event_block(self.data)
            self.assertIn('pull_request', on_block)
            for job_id, job in self.jobs.items():
                effective = job.get('permissions', self.data.get('permissions'))
                self.assertEqual(effective, {'contents': 'read'}, f'{job_id} for {context}')
                serialized = '\n'.join(_walk_strings(job))
                self.assertNotIn('secrets.', serialized)
                self.assertNotIn('head.repo', serialized)
                self.assertNotIn('github.token', serialized)
                self.assertNotIn('gh release', serialized)
                self.assertNotIn('signed-release', serialized)
                self.assertNotIn('head.repo', job.get('if', ''))
                self.assertNotIn('base.repo', job.get('if', ''))

    def test_diagnostic_artifact_upload_whitelist_only(self) -> None:
        job = self.jobs['rc-release']
        uploads = [
            step for step in job['steps']
            if isinstance(step.get('uses'), str) and step['uses'].startswith('actions/upload-artifact@')
        ]
        self.assertEqual(len(uploads), 1)
        upload = uploads[0]
        self.assertEqual(upload.get('if'), 'always()')
        paths = [line.strip() for line in upload['with']['path'].splitlines() if line.strip()]
        self.assertGreater(len(paths), 0)

        def allowed(path: str) -> bool:
            if path in {'dist/mapping.txt', 'dist/SHA256SUMS', 'rc-build.log'}:
                return True
            # Only direct APK files under dist/ (no directory wildcard or traversal).
            return bool(re.fullmatch(r'dist/xmsb-android-(?:debug|release-unsigned)-[A-Za-z0-9_.*{}$-]+\.apk', path))

        for path in paths:
            self.assertTrue(allowed(path), f'non-whitelisted artifact path: {path!r}')
            self.assertNotIn('..', path)
            self.assertFalse(path.endswith('/'), path)
            self.assertNotIn('apk-verification.json', path)
            self.assertNotIn('RELEASE_NOTES', path)
            self.assertNotIn('.env', path)
        self.assertTrue(any(p.endswith('.apk') for p in paths))
        self.assertIn('dist/mapping.txt', paths)
        self.assertIn('dist/SHA256SUMS', paths)
        self.assertIn('rc-build.log', paths)

    def test_redacted_log_pipeline_checks_producer_and_reader_exit_codes(self) -> None:
        job = self.jobs['rc-release']
        steps = [step for step in job['steps'] if 'redact_rc_log.py' in step.get('run', '')]
        self.assertEqual(len(steps), 1)
        script = steps[0]['run']
        self.assertIn('python3 tools/redact_rc_log.py rc-build.log', script)
        self.assertIn('PIPESTATUS[@]', script)
        self.assertIn('pipe_status[0]', script)
        self.assertIn('pipe_status[1]', script)
        self.assertIn('exit "${pipe_status[0]}"', script)
        self.assertIn('exit "${pipe_status[1]}"', script)
        self.assertNotIn('| tee', script)
        env = steps[0].get('env') or {}
        self.assertEqual(set(env), {'RC_TAG'})
        for key, value in env.items():
            self.assertNotIn('secrets.', str(value), key)
        # No signing-secret environment variable names are passed to the redactor.
        self.assertNotIn('XMSB_RELEASE', script)

    def test_build_and_instrumentation_jobs_do_not_reference_secrets_or_releases(self) -> None:
        for job_id in ('build', 'instrumentation'):
            job = self.jobs[job_id]
            serialized = '\n'.join(_walk_strings(job))
            self.assertNotIn('secrets.', serialized)
            self.assertNotIn('XMSB_RELEASE', serialized)
            self.assertNotIn('gh release', serialized)
            self.assertNotIn('signed-release', serialized)
            for step in job['steps']:
                if isinstance(step.get('uses'), str) and step['uses'].startswith('actions/upload-artifact@'):
                    paths = [p.strip() for p in step['with']['path'].splitlines() if p.strip()]
                    for path in paths:
                        self.assertNotIn('apk-verification.json', path)
                        self.assertNotIn('RELEASE_NOTES', path)


if __name__ == '__main__':
    unittest.main()
