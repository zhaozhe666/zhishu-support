"""Contract checks for the week-eight logout helper; no browser or network required."""
from contextlib import contextmanager
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from week8_auth import logout_confirmed


class LogoutConfirmedTests(unittest.TestCase):
    BASE = "https://isolated-client.invalid"

    def page(self, status, confirmation):
        response = SimpleNamespace(
            url=self.BASE + "/api/auth/logout",
            request=SimpleNamespace(method="POST"),
            status=status,
            headers={} if confirmation is None else {"x-auth-session-revoked": confirmation},
        )
        page = Mock()

        @contextmanager
        def expect_response(predicate):
            self.assertTrue(predicate(response))
            yield SimpleNamespace(value=response)

        page.expect_response.side_effect = expect_response
        return page

    def test_confirmed_204_checks_the_login_page(self):
        page = self.page(204, "true")
        with patch("week8_auth.expect") as expect:
            logout_confirmed(page, self.BASE)
        page.get_by_role.assert_called_once_with("button", name="退出", exact=True)
        page.get_by_role.return_value.click.assert_called_once_with()
        page.get_by_label.assert_called_once_with("用户名", exact=True)
        expect.assert_called_once_with(page.get_by_label.return_value)
        expect.return_value.to_be_visible.assert_called_once_with()

    def assert_rejected(self, status, confirmation):
        page = self.page(status, confirmation)
        with patch("week8_auth.expect") as expect:
            with self.assertRaises(AssertionError):
                logout_confirmed(page, self.BASE)
        page.get_by_label.assert_not_called()
        expect.assert_not_called()

    def test_anonymous_false_does_not_confirm_revocation(self):
        self.assert_rejected(204, "false")

    def test_missing_confirmation_does_not_confirm_revocation(self):
        self.assert_rejected(204, None)

    def test_non_204_cannot_confirm_even_with_true_header(self):
        self.assert_rejected(200, "true")


if __name__ == "__main__":
    unittest.main()
