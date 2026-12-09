package android.content;

/**
 * Mirror of the framework's hidden listener interface (same name, descriptor and single call), so
 * the Shizuku helper can register itself with the system clipboard service. At runtime the
 * framework's own class is used; this copy only exists so the code compiles.
 */
oneway interface IOnPrimaryClipChangedListener {
    void dispatchPrimaryClipChanged();
}
