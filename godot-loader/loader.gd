# The loader: the pack the page started (MsPortal.pack()) → load_resource_pack → its res://main.tscn.
# Every state goes back through MsPortal.state so the page's godot.state stream sees loading/failed here too.
extends Node

func _ready() -> void:
	if not Engine.has_singleton("MsPortal"):
		push_error("loader: no MsPortal singleton — not inside the shell")
		return
	var portal = Engine.get_singleton("MsPortal")
	var path: String = portal.pack()
	if path.is_empty():
		portal.state(JSON.stringify({"state": "failed", "detail": "loader: no pack"}))
		return
	if not ProjectSettings.load_resource_pack(path):
		portal.state(JSON.stringify({"state": "failed", "detail": "loader: pack refused " + path}))
		return
	portal.state(JSON.stringify({"state": "starting", "detail": "loader: pack loaded"}))
	# the pack's project carries its own main scene by our convention: res://main.tscn — switched AFTER this
	# frame: inside _ready the tree is still adding this scene, and remove_child refuses (measured on apk-see)
	_switch.call_deferred(portal)

func _switch(portal) -> void:
	var err := get_tree().change_scene_to_file("res://main.tscn")
	if err != OK:
		portal.state(JSON.stringify({"state": "failed", "detail": "loader: main.tscn " + str(err)}))
