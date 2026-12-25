Titan Optics - Moon reference asset

moon_reference_alpha.png is the semi-transparent reference image supplied by the user.
It is packaged unchanged. It is NOT yet a calibrated lunar atlas: its projection, camera
orientation, libration, phase, and crater coordinate system are unknown. Therefore the
capture pipeline does not paint or composite this image onto the photographed Moon and does
not claim exact crater registration from it. Using it as a pixel overlay without calibration
would risk halos, ghosting, false crater details, wrong lunar shape, and incorrect phase.

For accurate use, this image must be replaced or calibrated against a documented lunar
basemap (e.g. a suitable LRO/LROC product with known projection and geometry), then registered
to the actual observed phase and libration. Until that work is complete, real Camera2 frames
remain the sole source of final lunar pixels.
