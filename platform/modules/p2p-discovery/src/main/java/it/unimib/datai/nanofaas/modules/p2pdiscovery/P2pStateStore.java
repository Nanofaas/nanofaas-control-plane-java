package it.unimib.datai.nanofaas.modules.p2pdiscovery;

interface P2pStateStore {
    P2pFile load();

    void saveState(P2pFile.State state);
}
