package kumo;

/** Verifies a local identity. Authorization always comes from the console's account directory. */
interface AuthenticationProvider {
    String authenticate(String username, String password);
}
