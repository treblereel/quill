"""Tests for scenarios.retarget_receipts: a clone's compile receipts name the clone afterwards."""
import sys, tempfile, unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import scenarios


class RetargetReceiptsTest(unittest.TestCase):
    def test_receipts_naming_the_original_project_name_the_clone(self):
        with tempfile.TemporaryDirectory() as temp:
            clone = Path(temp, 'clone').resolve()
            receipt = clone / 'api/target/quill-java-test.properties'
            receipt.parent.mkdir(parents=True)
            receipt.write_text('compilationModule=/work/original/api\n'
                               'compilationRoot.path.0=/work/original/api/src/test/java\n'
                               'buildInput.path.0=/work/original/pom.xml\n'
                               'compiledOutput.path=/work/original/api/target/test-classes\n')
            own = clone / 'core/target/quill-java-main.properties'
            own.parent.mkdir(parents=True)
            own.write_text(f'compilationModule={clone}/core\n')

            self.assertEqual(1, scenarios.retarget_receipts(clone))

            self.assertEqual(f'compilationModule={clone}/api\n'
                             f'compilationRoot.path.0={clone}/api/src/test/java\n'
                             f'buildInput.path.0={clone}/pom.xml\n'
                             f'compiledOutput.path={clone}/api/target/test-classes\n',
                             receipt.read_text())
            self.assertEqual(f'compilationModule={clone}/core\n', own.read_text())
            self.assertEqual(0, scenarios.retarget_receipts(clone))


if __name__ == '__main__':
    unittest.main()
