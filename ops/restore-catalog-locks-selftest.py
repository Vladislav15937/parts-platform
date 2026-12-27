#!/usr/bin/env python3
"""Договор порядка relation locks shell/Java и обеих точек настоящего DROP."""
from pathlib import Path
import re
import subprocess
import unittest

ROOT = Path(__file__).resolve().parent.parent


class Contract(unittest.TestCase):
    def test_same_database_order(self):
        shell = subprocess.check_output(['bash', str(ROOT / 'ops/restore-catalog-locks.sh'), 't_001501'], text=True)
        java = (ROOT / 'src/main/java/ru/partsflow/platform/tenant/CatalogTableLocks.java').read_text()
        block = re.search(r'"""(.*?)"""', java, re.S).group(1)
        self.assertIn(' IN ACCESS SHARE MODE', block)
        self.assertIn(' IN ACCESS EXCLUSIVE MODE', shell)
        shell_block = shell[shell.index('DO $catalog_locks$'):shell.index('$catalog_locks$;') + len('$catalog_locks$;')]
        normalize = lambda sql: re.sub(r'\s+', ' ', sql.strip()).replace('ACCESS SHARE MODE', 'ACCESS EXCLUSIVE MODE')
        self.assertEqual(normalize(shell_block), normalize(block))
        self.assertIn('ORDER BY c.oid', block)
        self.assertTrue(shell.startswith('BEGIN;\n'))
        self.assertTrue(shell.endswith('DROP SCHEMA IF EXISTS t_001501 CASCADE;\nCOMMIT;\n'))

    def test_schema_is_data_not_sql(self):
        for value in ('catalog', 't_42', 't_000042; DROP SCHEMA catalog CASCADE', 't_000042\nCOMMIT;'):
            result = subprocess.run(['bash', str(ROOT / 'ops/restore-catalog-locks.sh'), value], capture_output=True)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, b'')

    def test_actual_entrypoints_use_contract(self):
        restore = (ROOT / 'ops/restore-tenant.sh').read_text()
        self.assertIn('. ops/restore-catalog-locks.sh', restore)
        self.assertIn('DROP_SQL="$(restore_drop_sql "$SCHEMA")" || exit $?', restore)
        self.assertIn('-c "$DROP_SQL"', restore)
        reader = (ROOT / 'src/main/java/ru/partsflow/inventory/PartService.java').read_text()
        method = reader[reader.index('public StockSearch searchAvailable(String query, int limit, StockFilter filter)'):]
        self.assertLess(method.index('CatalogTableLocks.beforeRead(jdbc)'), method.index('matchFor(query)'))
        catalog = (ROOT / 'src/main/java/ru/partsflow/inventory/CatalogService.java').read_text()
        methods = re.findall(r'public (?:boolean|void) addApplicability\([^)]*\) \{([^}]*)', catalog, re.S)
        self.assertEqual(len(methods), 2)
        for body in methods:
            self.assertTrue(body.strip().startswith('ru.partsflow.platform.tenant.CatalogTableLocks.beforeRead(jdbc);'))
        donor = (ROOT / 'src/main/java/ru/partsflow/inventory/PartDonorChange.java').read_text()
        body = donor[donor.index('public Part change('):]
        self.assertLess(body.index('CatalogTableLocks.beforeRead(jdbc)'), body.index('parts.findByIdForUpdate'))
        rehearsal = (ROOT / 'ops/rehearse-restore.py').read_text()
        self.assertIn('self.sql_here(support.command(["bash", str(ROOT / "ops/restore-catalog-locks.sh"), self.schema]))', rehearsal)
        self.assertEqual(len(re.findall(r'DROP SCHEMA', rehearsal)), 0)


if __name__ == '__main__':
    unittest.main()
